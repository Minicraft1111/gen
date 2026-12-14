package com.mcpebridge.translator;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mcpebridge.chunk.ChunkTranslator;
import com.mcpebridge.inventory.InventoryWindow;
import com.mcpebridge.inventory.ItemStack;
import com.mcpebridge.inventory.RecipeRegistry;
import com.mcpebridge.network.java.JavaVarIntCodec;
import com.mcpebridge.protocol.java.JavaPacketIds;
import com.mcpebridge.protocol.pe.PeMetadata;
import com.mcpebridge.protocol.pe.PeNbtReader;
import com.mcpebridge.protocol.pe.PePacketIds;
import com.mcpebridge.protocol.pe.PePacketIds.LogicalPacket;
import com.mcpebridge.protocol.pe.PeProtocolVersion;
import com.mcpebridge.registry.BlockPaletteTranslator;
import com.mcpebridge.registry.MapColorPalette;
import com.mcpebridge.session.BridgeSession;
import com.mcpebridge.skin.SkinService;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.zip.Deflater;

/**
 * Bidirectional multi-core protocol translator between Java Edition 1.8.8 (Protocol 47)
 * and Minecraft Pocket Edition 0.14.3 (p70, with optional 0.15.x compatibility).
 */
public final class PacketBridge {

    private static final double PE_EYE_OFFSET = 1.62;
    private static final float PE_EYE_OFFSET_F = 1.62f;
    private static final Pattern MC_COLOR_PATTERN = Pattern.compile("(?i)\\u00A7[0-9A-FK-OR]");

    private PacketBridge() {
    }

    // =========================================================================
    // PE 0.14.3 (p70) -> Java 1.8.8 (Protocol 47)
    // =========================================================================

    public static void handlePePacket(BridgeSession session, ByteBuf in) {
        if (!in.isReadable()) {
            return;
        }
        int pid = in.readUnsignedByte();
        PeProtocolVersion ver = session.peVersion;
        LogicalPacket logical = PePacketIds.decodeId(ver, pid);
        if (logical == null && session.autoNegotiateVersion) {
            PeProtocolVersion alt = (ver == PeProtocolVersion.MCPE_0_15)
                    ? PeProtocolVersion.MCPE_0_14
                    : PeProtocolVersion.MCPE_0_15;
            LogicalPacket altLogical = PePacketIds.decodeId(alt, pid);
            if (altLogical != null) {
                ver = alt;
                session.peVersion = alt;
                if (session.rakNetClient != null) {
                    session.rakNetClient.setActiveVersion(alt);
                }
                logical = altLogical;
            }
        }
        if (logical == null) {
            return;
        }

        if ((session.rakNetClient != null || session.enforcePreSpawnOrdering)
                && !session.spawned
                && logical != LogicalPacket.PLAY_STATUS
                && logical != LogicalPacket.DISCONNECT
                && logical != LogicalPacket.START_GAME
                && logical != LogicalPacket.CRAFTING_DATA) {
            if (session.preSpawnPePackets.size() < 1024) {
                in.readerIndex(in.readerIndex() - 1);
                session.preSpawnPePackets.addLast(in.retainedSlice());
            }
            return;
        }

        ByteBufAllocator alloc = session.javaChannel.alloc();

        switch (logical) {
            case PLAY_STATUS -> {
                int status = in.readInt();
                if (status == 0) { // LOGIN_SUCCESS -> request chunk radius
                    ByteBuf req = alloc.buffer(5);
                    req.writeByte(PePacketIds.wireId(ver, LogicalPacket.REQUEST_CHUNK_RADIUS));
                    req.writeInt(session.config.viewDistance());
                    session.sendToPe(req, true);
                } else if (status == 1 || status == 2) {
                    if (session.autoNegotiateVersion && !session.spawned && !session.fallbackAttempted
                            && ver == PeProtocolVersion.MCPE_0_15 && session.rakNetClient != null) {
                        session.rakNetClient.close("Negotiating MCPE 0.14.x fallback (status=" + status + ")");
                    } else {
                        sendJavaDisconnect(session, "MCPE server rejected login (status=" + status + ")");
                    }
                }
            }
            case DISCONNECT -> {
                String msg = readPeString(in);
                sendJavaDisconnect(session, msg.isEmpty() ? "Disconnected by MCPE server" : msg);
            }
            case START_GAME -> {
                in.readInt(); // seed
                int rawDimension = in.readByte();
                int dimension = normalizePeDimension(rawDimension);
                in.readInt(); // generator
                int gamemode = in.readInt() & 0x03;
                long eid = in.readLong();
                int spawnX = in.readInt();
                int spawnY = in.readInt();
                int spawnZ = in.readInt();
                float px = in.readFloat();
                float py = in.readFloat(); // PocketMine StartGamePacket::y is FEET Y
                float pz = in.readFloat();

                if (session.spawned) {
                    List<UUID> staleTab = new ArrayList<>(session.activePlayerListUuids);
                    for (UUID u : staleTab) {
                        if (!u.equals(session.uuid)) {
                            sendJavaPlayerListRemove(session, u);
                        }
                    }
                    session.realPlayerRawUuids.clear();
                    session.realPlayerJavaUuids.clear();
                    session.playerListProfiles.clear();
                    session.playerDisplayNames.clear();
                    session.resolvedPlayerSkins.clear();
                    session.lastSentPlayerTextureValue.clear();
                    session.activeSelfEffects.clear();
                    session.resetWorldState(true);
                }

                session.entityId = eid;
                int javaSelfEid = session.resolveJavaEntityId(eid);
                session.baseGamemode = gamemode;
                session.gamemode = gamemode;
                session.allowFlight = (gamemode == 1 || gamemode == 3);
                session.dimension = dimension;
                session.x = px;
                session.y = snapFeetPrecision(py);
                session.z = pz;
                session.spawnChunkX = Math.floorDiv((int) Math.floor(px), 16);
                session.spawnChunkZ = Math.floorDiv((int) Math.floor(pz), 16);
                session.chunksDelivered = 0;
                session.pendingInitialPosLook = true;

                // 1. Java Join Game (0x01)
                ByteBuf join = alloc.buffer(32);
                JavaVarIntCodec.writeVarInt(join, JavaPacketIds.PLAY_CB_JOIN_GAME);
                join.writeInt(javaSelfEid);
                join.writeByte(gamemode);
                join.writeByte(dimension);
                join.writeByte(1); // difficulty
                join.writeByte(session.config.maxPlayers());
                JavaVarIntCodec.writeString(join, "default");
                join.writeBoolean(false);
                session.sendToJava(join);

                // 2. Register self in Java Tab List (0x38) with Mojang textures
                String selfProfile = clampChars(session.username, 16);
                sendJavaPlayerListAdd(
                        session,
                        session.uuid,
                        selfProfile,
                        session.username,
                        session.gamemode,
                        session.mojangTextureValue,
                        session.mojangTextureSignature
                );

                // 3. Java Spawn Position (0x05)
                ByteBuf spawn = alloc.buffer(10);
                JavaVarIntCodec.writeVarInt(spawn, JavaPacketIds.PLAY_CB_SPAWN_POSITION);
                spawn.writeLong(JavaVarIntCodec.encodePosition(spawnX, spawnY, spawnZ));
                session.sendToJava(spawn);

                // 4. Java Player Abilities (0x39)
                sendJavaPlayerAbilities(session);

                // 5. Hold initial PlayerPosLook (0x08) until spawn footprint chunks arrive (with 3500ms fallback)
                // so the Java client never drops through unloaded terrain on login.
                scheduleFallbackPosLook(session);
                session.spawned = true;

                ByteBuf buffered;
                while ((buffered = session.preSpawnPePackets.pollFirst()) != null) {
                    try {
                        handlePePacket(session, buffered);
                    } finally {
                        buffered.release();
                    }
                }
            }
            case FULL_CHUNK_DATA -> {
                int chunkX = in.readInt();
                int chunkZ = in.readInt();
                int order = in.readUnsignedByte();
                int dataLen = in.readInt();
                if (dataLen <= 0 || in.readableBytes() < dataLen) {
                    return;
                }
                byte[] chunkBytes = new byte[dataLen];
                in.readBytes(chunkBytes);

                final long expectedGen = session.worldGeneration;
                session.evictCachedChunk(chunkX, chunkZ);
                destroyItemFramesInChunk(session, chunkX, chunkZ);

                CompletableFuture
                        .supplyAsync(
                                () -> session.chunkTranslator.translateFullChunk(alloc, chunkX, chunkZ, order, chunkBytes),
                                session.computeExecutor
                        )
                        .thenAccept(converted -> {
                            if (session.javaChannel.isActive()) {
                                session.javaChannel.eventLoop().execute(() -> {
                                    if (!session.javaChannel.isActive() || session.worldGeneration != expectedGen) {
                                        converted.javaPacketBuf().release();
                                        return;
                                    }
                                    session.cacheChunkBlocks(
                                            chunkX, chunkZ, converted.sectionBlockIds(), converted.sectionBlockMetas()
                                    );
                                    ByteBuf pktBuf = converted.javaPacketBuf();
                                    byte[] rawChunkPkt = new byte[pktBuf.readableBytes()];
                                    pktBuf.getBytes(pktBuf.readerIndex(), rawChunkPkt);
                                    session.cacheJavaChunkPacket(chunkX, chunkZ, rawChunkPkt);
                                    session.sendToJava(pktBuf);
                                    if (converted.blockEntities() != null && !converted.blockEntities().isEmpty()) {
                                        for (Map<String, Object> be : converted.blockEntities()) {
                                            int bx = PeNbtReader.getInt(be, "x", 0);
                                            int by = PeNbtReader.getInt(be, "y", 0);
                                            int bz = PeNbtReader.getInt(be, "z", 0);
                                            handlePeBlockEntityCompound(session, bx, by, bz, be);
                                        }
                                    }
                                    List<BridgeSession.PendingBlockEntity> pending = session.drainPendingBlockEntities(chunkX, chunkZ);
                                    for (BridgeSession.PendingBlockEntity pbe : pending) {
                                        handlePeBlockEntityCompound(session, pbe.x(), pbe.y(), pbe.z(), pbe.tag());
                                    }
                                    session.chunksDelivered++;
                                    if (session.pendingInitialPosLook && isSpawnFootprintCached(session)) {
                                        flushInitialPosLook(session);
                                    }
                                });
                            } else {
                                converted.javaPacketBuf().release();
                            }
                        });
            }
            case UPDATE_BLOCK -> {
                if (ver == PeProtocolVersion.MCPE_0_14) {
                    int count = in.readInt();
                    for (int i = 0; i < count && in.readableBytes() >= 11; i++) {
                        readAndForwardSingleBlockUpdate(session, alloc, in);
                    }
                } else if (in.readableBytes() >= 11) {
                    readAndForwardSingleBlockUpdate(session, alloc, in);
                }
            }
            case TEXT -> {
                int type = in.readUnsignedByte();
                JsonObject json = new JsonObject();
                byte chatPos = 0;

                if (type == 2) { // TYPE_TRANSLATION
                    String message = readPeString(in);
                    int paramCount = in.isReadable() ? in.readUnsignedByte() : 0;
                    JsonArray withArr = new JsonArray();
                    for (int i = 0; i < paramCount && in.readableBytes() >= 2; i++) {
                        JsonObject arg = new JsonObject();
                        arg.addProperty("text", clampChars(readPeString(in), 512));
                        withArr.add(arg);
                    }
                    json.addProperty("translate", clampChars(message, 1024));
                    if (withArr.size() > 0) {
                        json.add("with", withArr);
                    }
                    chatPos = 0;
                } else if (type == 1) { // TYPE_CHAT
                    String source = readPeString(in);
                    String message = readPeString(in);
                    String rendered = source.isEmpty() ? message : ("<" + source + "> " + message);
                    json.addProperty("text", clampChars(rendered, 8192));
                    chatPos = 0;
                } else if (type == 3) { // TYPE_POPUP (source = message, message = subtitle)
                    String source = readPeString(in);
                    String message = readPeString(in);
                    String combined;
                    if (!source.isEmpty() && !message.isEmpty()) {
                        combined = source + " \u00A77- \u00A7r" + message;
                    } else {
                        combined = !source.isEmpty() ? source : message;
                    }
                    json.addProperty("text", clampChars(flattenHudLines(combined), 8192));
                    chatPos = 2; // Action Bar
                } else if (type == 4) { // TYPE_TIP in 0.14.3 / 0.15 (single string, HUD above hotbar)
                    String message = readPeString(in);
                    // Handle rare forks that encode source+message in type 4
                    if (in.readableBytes() >= 2 && message.length() <= 64) {
                        int peekLen = in.getUnsignedShort(in.readerIndex());
                        if (peekLen + 2 == in.readableBytes()) {
                            String subtitle = readPeString(in);
                            if (!subtitle.isEmpty()) {
                                message = message.isEmpty() ? subtitle : (message + " \u00A77- \u00A7r" + subtitle);
                            }
                        }
                    }
                    json.addProperty("text", clampChars(flattenHudLines(message), 8192));
                    chatPos = 2; // Action Bar
                } else { // TYPE_RAW (0), TYPE_SYSTEM (5), etc.
                    String message = readPeString(in);
                    json.addProperty("text", clampChars(message, 8192));
                    chatPos = 0;
                }

                ByteBuf chat = alloc.buffer(64);
                JavaVarIntCodec.writeVarInt(chat, JavaPacketIds.PLAY_CB_CHAT_MESSAGE);
                JavaVarIntCodec.writeString(chat, json.toString());
                chat.writeByte(chatPos);
                session.sendToJava(chat);
            }
            case SET_TIME -> {
                int time = in.readInt();
                ByteBuf pkt = alloc.buffer(18);
                JavaVarIntCodec.writeVarInt(pkt, JavaPacketIds.PLAY_CB_TIME_UPDATE);
                pkt.writeLong(time);
                pkt.writeLong(time);
                session.sendToJava(pkt);
            }
            case SET_HEALTH -> {
                int health = in.readInt();
                boolean wasDead = session.awaitingRespawn || session.health <= 0f;
                session.health = Math.max(0f, Math.min(20f, (float) health));
                if (session.health <= 0f) {
                    session.awaitingRespawn = true;
                    session.activeSelfEffects.clear();
                }
                sendJavaUpdateHealth(session);
                if (wasDead && session.health > 0f && session.clientRequestedRespawn) {
                    scheduleRespawnCompletionFallback(session, 250);
                }
            }
            case UPDATE_ATTRIBUTES -> {
                if (in.readableBytes() < 10) {
                    return;
                }
                long eid = in.readLong();
                int count = in.readUnsignedShort();
                boolean healthOrFoodChanged = false;
                boolean xpChanged = false;
                Float movementSpeed = null;
                boolean wasDead = session.awaitingRespawn || session.health <= 0f;
                for (int i = 0; i < count && in.readableBytes() >= 14; i++) {
                    in.readFloat(); // min
                    in.readFloat(); // max
                    float value = in.readFloat();
                    String attrName = readPeString(in);
                    if (eid == 0L || eid == session.entityId) {
                        if (attrName.endsWith("health")) {
                            session.health = Math.max(0f, Math.min(20f, value));
                            if (session.health <= 0f) {
                                session.awaitingRespawn = true;
                                session.activeSelfEffects.clear();
                            }
                            healthOrFoodChanged = true;
                        } else if (attrName.endsWith("hunger")) {
                            session.food = Math.max(0f, Math.min(20f, value));
                            healthOrFoodChanged = true;
                        } else if (attrName.endsWith("saturation")) {
                            session.saturation = Math.max(0f, Math.min(20f, value));
                            healthOrFoodChanged = true;
                        } else if (attrName.endsWith("level")) {
                            session.xpLevel = Math.max(0, (int) value);
                            xpChanged = true;
                        } else if (attrName.endsWith("experience")) {
                            session.xpProgress = Math.max(0f, Math.min(1f, value));
                            xpChanged = true;
                        } else if (attrName.endsWith("movement") || attrName.endsWith("movementSpeed")) {
                            movementSpeed = value;
                        }
                    }
                }
                if (healthOrFoodChanged) {
                    sendJavaUpdateHealth(session);
                }
                if (wasDead && session.health > 0f && session.clientRequestedRespawn) {
                    scheduleRespawnCompletionFallback(session, 250);
                }
                if (xpChanged) {
                    ByteBuf xp = alloc.buffer(12);
                    JavaVarIntCodec.writeVarInt(xp, JavaPacketIds.PLAY_CB_SET_EXPERIENCE);
                    xp.writeFloat(session.xpProgress);
                    JavaVarIntCodec.writeVarInt(xp, session.xpLevel);
                    JavaVarIntCodec.writeVarInt(xp, 0);
                    session.sendToJava(xp);
                }
                if (movementSpeed != null
                        && !session.activeSelfEffects.containsKey(1)
                        && !session.activeSelfEffects.containsKey(2)
                        && Math.abs(movementSpeed - 0.1f) > 1e-4f) {
                    sendJavaMovementSpeedAttribute(session, Math.max(0.01f, Math.min(1.0f, movementSpeed)));
                }
            }
            case ENTITY_EVENT -> {
                if (in.readableBytes() < 9) {
                    return;
                }
                long eid = in.readLong();
                int event = in.readUnsignedByte();
                if (event == 3 && (eid == 0L || eid == session.entityId)) {
                    session.awaitingRespawn = true;
                    session.activeSelfEffects.clear();
                }
                if (event == 2 || event == 3 || event == 9) {
                    long targetPeEid = (eid == 0L) ? session.entityId : eid;
                    int targetEid = session.resolveJavaEntityId(targetPeEid);
                    ByteBuf status = alloc.buffer(6);
                    JavaVarIntCodec.writeVarInt(status, JavaPacketIds.PLAY_CB_ENTITY_STATUS);
                    status.writeInt(targetEid);
                    status.writeByte(event);
                    session.sendToJava(status);
                }
            }
            case MOB_EFFECT -> {
                if (in.readableBytes() < 10) {
                    return;
                }
                long eid = in.readLong();
                int eventId = in.readUnsignedByte();
                int effectId = in.readUnsignedByte();
                long targetPeEid = (eid == 0L) ? session.entityId : eid;
                int javaEid = session.resolveJavaEntityId(targetPeEid);
                boolean isSelf = (eid == 0L || eid == session.entityId);

                if (eventId == 3) { // EVENT_REMOVE
                    if (isSelf) {
                        session.activeSelfEffects.remove(effectId);
                    }
                    sendJavaRemoveEntityEffect(session, javaEid, effectId);
                } else if (eventId == 1 || eventId == 2) { // EVENT_ADD or EVENT_MODIFY
                    int amplifier = 0;
                    boolean particles = true;
                    int duration = 600;
                    if (in.readableBytes() >= 9) {
                        // Some 0.15 forks encode amplifier as 4-byte int
                        amplifier = in.readInt();
                        particles = in.readByte() != 0;
                        duration = in.readInt();
                    } else if (in.readableBytes() >= 6) {
                        amplifier = in.readByte();
                        particles = in.readByte() != 0;
                        duration = in.readInt();
                    } else if (in.readableBytes() >= 2) {
                        amplifier = in.readByte();
                        particles = in.readByte() != 0;
                    }
                    int clampedAmp = Math.max(0, Math.min(127, amplifier));
                    int clampedDuration = (duration < 0 || duration > 32767) ? 32767 : duration;
                    if (eventId == 2) {
                        sendJavaRemoveEntityEffect(session, javaEid, effectId);
                    }
                    sendJavaEntityEffect(session, javaEid, effectId, clampedAmp, clampedDuration, particles);
                    if (isSelf) {
                        session.activeSelfEffects.put(effectId,
                                new BridgeSession.ActivePotionEffect(effectId, clampedAmp, clampedDuration, particles));
                    }
                }
            }
            case CHANGE_DIMENSION -> {
                if (!in.isReadable()) {
                    return;
                }
                int rawDim = in.readByte();
                int newDim = normalizePeDimension(rawDim);
                if (in.readableBytes() >= 12) {
                    float px = in.readFloat();
                    float py = in.readFloat();
                    float pz = in.readFloat();
                    session.x = px;
                    session.y = snapFeetPrecision(py);
                    session.z = pz;
                    session.spawnChunkX = Math.floorDiv((int) Math.floor(px), 16);
                    session.spawnChunkZ = Math.floorDiv((int) Math.floor(pz), 16);
                }
                session.resetWorldState(true);
                int prevDim = session.dimension;
                if (newDim == prevDim) {
                    int tempDim = (newDim == 0) ? 1 : 0;
                    sendJavaRespawnPacket(session, tempDim, session.gamemode);
                }
                session.dimension = newDim;
                sendJavaRespawnPacket(session, newDim, session.gamemode);
                sendJavaPlayerAbilities(session);
                sendJavaHeldItemChange(session);
                sendJavaUpdateHealth(session);
                reemitActiveSelfEffects(session);
                session.pendingInitialPosLook = true;
                scheduleFallbackPosLook(session, 1500);
            }
            case SET_PLAYER_GAMETYPE -> {
                if (in.readableBytes() < 4) {
                    return;
                }
                int gm = in.readInt();
                session.baseGamemode = gm & 0x03;
                int effectiveGm = resolveEffectiveGamemode(session);
                if ((gm & 0x03) == 1) {
                    session.allowFlight = true;
                } else if ((session.adventureFlags & 0x80) == 0 && (session.adventureFlags & 0x100) == 0) {
                    session.allowFlight = false;
                }
                applyJavaGamemodeUpdate(session, effectiveGm);
            }
            case ADVENTURE_SETTINGS -> {
                if (in.readableBytes() < 4) {
                    return;
                }
                int flags = in.readInt();
                session.adventureFlags = flags;
                session.allowFlight = (flags & 0x80) != 0
                        || (flags & 0x100) != 0
                        || (session.baseGamemode & 0x01) != 0;
                int effectiveGm = resolveEffectiveGamemode(session);
                if (effectiveGm != session.gamemode) {
                    applyJavaGamemodeUpdate(session, effectiveGm);
                } else {
                    sendJavaPlayerAbilities(session);
                }
            }
            case PLAYER_LIST -> {
                if (in.readableBytes() < 5) {
                    return;
                }
                int type = in.readUnsignedByte();
                int count = in.readInt();
                if (type == 0) {
                    for (int i = 0; i < count && in.readableBytes() >= 28; i++) {
                        UUID rawUuid = readUuid(in);
                        long eid = in.readLong();
                        String name = readPeString(in);
                        String skinId = readPeString(in);
                        byte[] skinData = readPeBytes(in);

                        session.rawPlayerDisplayNames.put(rawUuid, name);
                        if (skinId != null && !skinId.isEmpty()) {
                            session.rawPlayerPeSkinIds.put(rawUuid, skinId);
                        }
                        if (skinData != null && skinData.length > 0) {
                            session.rawPlayerPeSkinData.put(rawUuid, skinData);
                        }

                        if (rawUuid.equals(session.uuid) && (eid == 0L || eid == session.entityId)) {
                            resolveSelfPluginSkinUpdate(session, name, skinId, skinData);
                            continue;
                        }

                        boolean nonZeroUuid = rawUuid.getMostSignificantBits() != 0L || rawUuid.getLeastSignificantBits() != 0L;
                        if (nonZeroUuid) {
                            session.realPlayerRawUuids.add(rawUuid);
                        }

                        if (eid != 0L) {
                            UUID javaUuid = session.resolveOrAliasJavaUuid(eid, rawUuid);
                            if (nonZeroUuid && javaUuid.equals(rawUuid)) {
                                session.realPlayerJavaUuids.add(javaUuid);
                            }
                            session.bumpTabRemovalEpoch(javaUuid);
                            registerPlayerListAndResolveSkin(session, javaUuid, name, skinId, skinData);
                        } else {
                            Set<Long> liveEntities = session.rawUuidToEntities.get(rawUuid);
                            if (liveEntities != null && !liveEntities.isEmpty()) {
                                for (long liveEid : liveEntities) {
                                    UUID javaUuid = session.entityToJavaUuid.get(liveEid);
                                    if (javaUuid != null) {
                                        if (nonZeroUuid && javaUuid.equals(rawUuid)) {
                                            session.realPlayerJavaUuids.add(javaUuid);
                                        }
                                        session.bumpTabRemovalEpoch(javaUuid);
                                        registerPlayerListAndResolveSkin(session, javaUuid, name, skinId, skinData);
                                    }
                                }
                            } else {
                                if (nonZeroUuid) {
                                    session.realPlayerJavaUuids.add(rawUuid);
                                }
                                session.bumpTabRemovalEpoch(rawUuid);
                                registerPlayerListAndResolveSkin(session, rawUuid, name, skinId, skinData);
                            }
                        }
                    }
                } else if (type == 1) {
                    for (int i = 0; i < count && in.readableBytes() >= 16; i++) {
                        UUID rawUuid = readUuid(in);
                        if (!rawUuid.equals(session.uuid)) {
                            session.realPlayerRawUuids.remove(rawUuid);
                            Set<Long> liveEntities = session.rawUuidToEntities.get(rawUuid);
                            if (liveEntities != null && !liveEntities.isEmpty()) {
                                for (long liveEid : liveEntities) {
                                    UUID javaUuid = session.entityToJavaUuid.get(liveEid);
                                    if (javaUuid != null) {
                                        session.realPlayerJavaUuids.remove(javaUuid);
                                        session.pendingPlayerListRemovals.add(javaUuid);
                                        scheduleNpcTabRemoval(session, javaUuid, 500);
                                    }
                                }
                            } else if (session.javaUuidOwnerEntityId.containsKey(rawUuid)) {
                                session.realPlayerJavaUuids.remove(rawUuid);
                                session.pendingPlayerListRemovals.add(rawUuid);
                                scheduleNpcTabRemoval(session, rawUuid, 500);
                            } else {
                                session.realPlayerJavaUuids.remove(rawUuid);
                                session.playerListProfiles.remove(rawUuid);
                                session.playerDisplayNames.remove(rawUuid);
                                session.resolvedPlayerSkins.remove(rawUuid);
                                session.lastSentPlayerTextureValue.remove(rawUuid);
                                sendJavaPlayerListRemove(session, rawUuid);
                            }
                        }
                    }
                }
            }
            case MOVE_PLAYER -> {
                long eid = in.readLong();
                float px = in.readFloat();
                float py = in.readFloat(); // PocketMine MovePlayerPacket::y is EYE Y (feetY + 1.62)
                float pz = in.readFloat();
                float headYaw = in.readFloat();
                float bodyYaw = in.readFloat();
                float pitch = in.readFloat();
                double feetY = peEyeToFeetY(py);
                if (eid == 0L || eid == session.entityId) {
                    session.x = px;
                    session.y = feetY;
                    session.z = pz;
                    session.yaw = headYaw;
                    session.pitch = pitch;
                    session.spawnChunkX = Math.floorDiv((int) Math.floor(px), 16);
                    session.spawnChunkZ = Math.floorDiv((int) Math.floor(pz), 16);
                    if (session.pendingInitialPosLook) {
                        if (isSpawnFootprintCached(session)) {
                            flushInitialPosLook(session);
                        }
                    } else if (!isSpawnFootprintCached(session)) {
                        session.pendingInitialPosLook = true;
                        scheduleFallbackPosLook(session, 800);
                    } else {
                        adjustSpawnYAboveCachedSurface(session);
                        sendJavaPlayerPosLook(session, session.x, session.y, session.z, headYaw, pitch);
                    }
                } else {
                    int javaEid = session.resolveJavaEntityId(eid);
                    BridgeSession.SpawnedPlayerState prev = session.spawnedRemotePlayers.get(eid);
                    if (prev != null) {
                        session.spawnedRemotePlayers.put(eid, prev.withPos(px, feetY, pz, bodyYaw, headYaw, pitch));
                    }
                    BridgeSession.TrackedEntityState tracked = session.trackedEntities.get(eid);
                    if (tracked != null) {
                        session.trackedEntities.put(eid, tracked.withPos(px, feetY, pz, bodyYaw, pitch));
                        if (!tracked.pureHologram()) {
                            sendJavaEntityTeleport(session, javaEid, px, feetY, pz, bodyYaw, pitch);
                            sendJavaEntityHeadLook(session, javaEid, headYaw);
                        }
                        teleportHologramLines(session, tracked, px, feetY, pz, true);
                    } else {
                        sendJavaEntityTeleport(session, javaEid, px, feetY, pz, bodyYaw, pitch);
                        sendJavaEntityHeadLook(session, javaEid, headYaw);
                    }
                }
            }
            case RESPAWN -> {
                if (in.readableBytes() < 12) {
                    return;
                }
                float px = in.readFloat();
                float py = in.readFloat(); // PocketMine RespawnPacket::y is FEET Y
                float pz = in.readFloat();
                session.x = px;
                session.y = snapFeetPrecision(py);
                session.z = pz;
                session.spawnChunkX = Math.floorDiv((int) Math.floor(px), 16);
                session.spawnChunkZ = Math.floorDiv((int) Math.floor(pz), 16);
                if (session.awaitingRespawn || session.clientRequestedRespawn || session.health <= 0f) {
                    session.cancelPendingPosLook();
                    session.cancelPendingRespawnFallback();
                    session.pendingInitialPosLook = false;
                    session.health = 20.0f;
                    session.food = 20.0f;
                    session.saturation = 5.0f;
                    adjustSpawnYAboveCachedSurface(session);
                    sendJavaRespawnSequence(session);
                } else if (session.pendingInitialPosLook) {
                    // PocketMine doFirstSpawn() emits RespawnPacket during initial join before terrain finishes loading
                    if (isSpawnFootprintCached(session)) {
                        flushInitialPosLook(session);
                    }
                } else if (!isSpawnFootprintCached(session)) {
                    session.pendingInitialPosLook = true;
                    scheduleFallbackPosLook(session, 800);
                } else {
                    adjustSpawnYAboveCachedSurface(session);
                    sendJavaPlayerPosLook(session, session.x, session.y, session.z, session.yaw, session.pitch);
                }
            }
            case ADD_PLAYER -> {
                UUID rawUuid = readUuid(in);
                String name = readPeString(in);
                long eid = in.readLong();
                float px = in.readFloat();
                float py = in.readFloat(); // PocketMine AddPlayerPacket::y is FEET Y
                float pz = in.readFloat();
                in.skipBytes(12); // speedX/Y/Z
                float yaw = in.readFloat();
                float headYaw = in.readFloat();
                float pitch = in.readFloat();
                ItemStack held = translatePeSlotToJava(session, ItemStack.readPeSlot(in));
                PeMetadata meta = PeMetadata.read(in);
                if (eid == 0L || eid == session.entityId) {
                    return;
                }
                int javaEid = session.resolveJavaEntityId(eid);
                BridgeSession.TrackedEntityState oldTracked = session.trackedEntities.get(eid);
                if (oldTracked != null) {
                    List<Integer> destroyOld = new ArrayList<>();
                    if (!oldTracked.pureHologram()) {
                        destroyOld.add(javaEid);
                    }
                    if (!oldTracked.hologramArmorStandIds().isEmpty()) {
                        destroyOld.addAll(oldTracked.hologramArmorStandIds());
                    }
                    destroyJavaEntities(session, destroyOld);
                }

                UUID javaUuid = session.resolveOrAliasJavaUuid(eid, rawUuid);
                String savedSkinId = session.playerPeSkinIds.get(javaUuid);
                if (savedSkinId == null || savedSkinId.isEmpty()) {
                    savedSkinId = session.rawPlayerPeSkinIds.get(rawUuid);
                    if (savedSkinId != null && !savedSkinId.isEmpty()) {
                        session.playerPeSkinIds.put(javaUuid, savedSkinId);
                    }
                }
                byte[] savedSkinData = session.playerPeSkinData.get(javaUuid);
                if (!SkinService.isRenderableMcpeSkin(savedSkinData)) {
                    byte[] rawSkinData = session.rawPlayerPeSkinData.get(rawUuid);
                    if (SkinService.isRenderableMcpeSkin(rawSkinData)) {
                        savedSkinData = rawSkinData;
                        session.playerPeSkinData.put(javaUuid, rawSkinData);
                    }
                }
                final String effectiveName = (name == null || name.isEmpty())
                        ? session.rawPlayerDisplayNames.getOrDefault(rawUuid, name)
                        : name;

                String rawTag = meta.nametag() != null ? meta.nametag() : effectiveName;
                boolean invisible = meta.isInvisible();
                boolean showTag = meta.showNametag() == null || meta.showNametag();
                boolean hasMetadataBlock = meta.flags() != null || meta.nametag() != null || meta.showNametag() != null;
                boolean hasBlankName = effectiveName == null || effectiveName.trim().isEmpty();
                boolean hasSkin = SkinService.isRenderableMcpeSkin(savedSkinData);

                // Only treat AddPlayer as pure FloatingTextParticle hologram when invisible, nameless/tag-only, AND without a player skin
                if (invisible && hasBlankName && !hasSkin) {
                    List<Integer> holoIds = (rawTag != null && !rawTag.trim().isEmpty())
                            ? spawnHologramLines(session, px, py, pz, rawTag, false)
                            : Collections.emptyList();
                    session.trackedEntities.put(eid, new BridgeSession.TrackedEntityState(
                            eid, true, javaUuid, px, py, pz, yaw, pitch, true, true, rawTag != null ? rawTag : "", true, holoIds
                    ));
                    return;
                }

                String profileName = session.playerListProfiles.computeIfAbsent(
                        javaUuid, u -> sanitizeJavaProfileName(effectiveName, u));
                if (effectiveName != null) {
                    session.playerDisplayNames.putIfAbsent(javaUuid, effectiveName);
                }
                session.pendingPlayerListRemovals.remove(javaUuid);
                boolean isRealPlayer = (rawUuid.getMostSignificantBits() != 0L || rawUuid.getLeastSignificantBits() != 0L)
                        && session.realPlayerRawUuids.contains(rawUuid)
                        && javaUuid.equals(rawUuid);
                if (isRealPlayer) {
                    session.realPlayerJavaUuids.add(javaUuid);
                }
                session.bumpTabRemovalEpoch(javaUuid);

                boolean hadTab = session.activePlayerListUuids.contains(javaUuid);
                if (!hadTab || !session.resolvedPlayerSkins.containsKey(javaUuid)) {
                    sendRemotePlayerTabAndResolveSkin(session, javaUuid, profileName, effectiveName, savedSkinId, savedSkinData, 0);
                }

                BridgeSession.SpawnedPlayerState prevSpawned = session.spawnedRemotePlayers.get(eid);
                BridgeSession.SpawnedPlayerState state = new BridgeSession.SpawnedPlayerState(
                        eid, javaUuid, px, py, pz, yaw, headYaw, pitch,
                        held.isEmpty() ? 0 : held.id(), held,
                        prevSpawned != null ? prevSpawned.helmet() : ItemStack.EMPTY,
                        prevSpawned != null ? prevSpawned.chestplate() : ItemStack.EMPTY,
                        prevSpawned != null ? prevSpawned.leggings() : ItemStack.EMPTY,
                        prevSpawned != null ? prevSpawned.boots() : ItemStack.EMPTY);
                session.spawnedRemotePlayers.put(eid, state);
                sendJavaSpawnPlayer(session, javaEid, state, invisible);
                sendJavaEntityHeadLook(session, javaEid, headYaw);

                if (!held.isEmpty()) {
                    sendJavaEntityEquipment(session, javaEid, 0, held);
                }

                List<Integer> holoIds = Collections.emptyList();
                if (hasMetadataBlock && rawTag != null && (rawTag.indexOf('\n') >= 0 || (rawTag.length() > 16 && !rawTag.equals(profileName)))) {
                    hideJavaNametagWithTeam(session, profileName);
                    if (showTag && !rawTag.trim().isEmpty()) {
                        holoIds = spawnHologramLines(session, px, py, pz, rawTag, true);
                    }
                }
                session.trackedEntities.put(eid, new BridgeSession.TrackedEntityState(
                        eid, true, javaUuid, px, py, pz, yaw, pitch, false, invisible, rawTag, showTag, holoIds
                ));
                if (!isRealPlayer) {
                    scheduleNpcTabRemoval(session, javaUuid, 600);
                }
            }
            case ADD_ITEM_ENTITY -> {
                if (in.readableBytes() < 10) {
                    return;
                }
                long eid = in.readLong();
                ItemStack peItem = ItemStack.readPeSlot(in);
                if (in.readableBytes() < 24) {
                    return;
                }
                float px = in.readFloat();
                float py = in.readFloat();
                float pz = in.readFloat();
                float sx = in.readFloat();
                float sy = in.readFloat();
                float sz = in.readFloat();

                ItemStack javaItem = translatePeSlotToJava(session, peItem);
                if (javaItem.isEmpty()) {
                    javaItem = ItemStack.of(1, 1, 0);
                }
                int javaEid = session.resolveJavaEntityId(eid);

                // 1. Java Spawn Object (0x0E, type=2 ItemStack, data=1 carries initial velocity)
                ByteBuf spawnObj = alloc.buffer(32);
                JavaVarIntCodec.writeVarInt(spawnObj, JavaPacketIds.PLAY_CB_SPAWN_OBJECT);
                JavaVarIntCodec.writeVarInt(spawnObj, javaEid);
                spawnObj.writeByte(2);
                spawnObj.writeInt((int) Math.floor(px * 32.0));
                spawnObj.writeInt((int) Math.floor(py * 32.0));
                spawnObj.writeInt((int) Math.floor(pz * 32.0));
                spawnObj.writeByte(0);
                spawnObj.writeByte(0);
                spawnObj.writeInt(1);
                spawnObj.writeShort(clampVelocity(sx));
                spawnObj.writeShort(clampVelocity(sy));
                spawnObj.writeShort(clampVelocity(sz));
                session.sendToJava(spawnObj);

                // 2. Java Entity Metadata (0x1C): index 10, type 5 (Slot) -> header 0xAA
                ByteBuf meta = alloc.buffer(24);
                JavaVarIntCodec.writeVarInt(meta, JavaPacketIds.PLAY_CB_ENTITY_METADATA);
                JavaVarIntCodec.writeVarInt(meta, javaEid);
                meta.writeByte((5 << 5) | 10);
                ItemStack.writeJavaSlot(meta, javaItem);
                meta.writeByte(0x7F);
                session.sendToJava(meta);
            }
            case TAKE_ITEM_ENTITY -> {
                if (in.readableBytes() < 16) {
                    return;
                }
                long targetItemEid = in.readLong();
                long collectorEid = in.readLong();
                long actualCollectorPe = (collectorEid == 0L) ? session.entityId : collectorEid;

                ByteBuf collect = alloc.buffer(12);
                JavaVarIntCodec.writeVarInt(collect, JavaPacketIds.PLAY_CB_COLLECT_ITEM);
                JavaVarIntCodec.writeVarInt(collect, session.resolveJavaEntityId(targetItemEid));
                JavaVarIntCodec.writeVarInt(collect, session.resolveJavaEntityId(actualCollectorPe));
                session.sendToJava(collect);
            }
            case SET_ENTITY_MOTION -> {
                if (in.readableBytes() < 4) {
                    return;
                }
                int count = in.readInt();
                for (int i = 0; i < count && in.readableBytes() >= 20; i++) {
                    long eid = in.readLong();
                    float sx = in.readFloat();
                    float sy = in.readFloat();
                    float sz = in.readFloat();
                    int javaEid = session.resolveJavaEntityId((eid == 0L) ? session.entityId : eid);
                    ByteBuf vel = alloc.buffer(14);
                    JavaVarIntCodec.writeVarInt(vel, JavaPacketIds.PLAY_CB_ENTITY_VELOCITY);
                    JavaVarIntCodec.writeVarInt(vel, javaEid);
                    vel.writeShort(clampVelocity(sx));
                    vel.writeShort(clampVelocity(sy));
                    vel.writeShort(clampVelocity(sz));
                    session.sendToJava(vel);
                }
            }
            case ADD_ENTITY -> {
                long eid = in.readLong();
                int type = in.readInt();
                float px = in.readFloat();
                float py = in.readFloat();
                float pz = in.readFloat();
                float sx = in.readFloat();
                float sy = in.readFloat();
                float sz = in.readFloat();
                float yaw = in.readFloat();
                float pitch = in.readFloat();
                // MCPE 0.14.3 / 0.15 AddEntityPacket has NO modifiers int; metadata follows immediately after pitch
                PeMetadata meta = PeMetadata.read(in);
                int javaEid = session.resolveJavaEntityId(eid);
                BridgeSession.TrackedEntityState oldTracked = session.trackedEntities.get(eid);
                if (oldTracked != null) {
                    List<Integer> destroyOld = new ArrayList<>();
                    if (!oldTracked.pureHologram()) {
                        destroyOld.add(javaEid);
                    }
                    if (!oldTracked.hologramArmorStandIds().isEmpty()) {
                        destroyOld.addAll(oldTracked.hologramArmorStandIds());
                    }
                    destroyJavaEntities(session, destroyOld);
                }

                boolean invisible = meta.isInvisible();
                String nametag = meta.nametag() != null ? meta.nametag() : "";
                boolean showTag = meta.showNametag() == null || meta.showNametag();
                boolean holoCarrierType = (type == 64 || type == 61);

                // Pure hologram entity (PocketMine FloatingTextParticle sends ItemEntity type=64 or ArmorStand/Slime invisible with nametag)
                if ((invisible && !nametag.trim().isEmpty()) || holoCarrierType) {
                    List<Integer> holoIds = !nametag.trim().isEmpty()
                            ? spawnHologramLines(session, px, py, pz, nametag, false)
                            : Collections.emptyList();
                    session.trackedEntities.put(eid, new BridgeSession.TrackedEntityState(
                            eid, false, null, px, py, pz, yaw, pitch, true, true, nametag, true, holoIds
                    ));
                    return;
                }

                // PE XP Orb (69) -> Java Spawn Experience Orb (0x11)
                if (type == 69) {
                    ByteBuf orb = alloc.buffer(20);
                    JavaVarIntCodec.writeVarInt(orb, JavaPacketIds.PLAY_CB_SPAWN_EXPERIENCE_ORB);
                    JavaVarIntCodec.writeVarInt(orb, javaEid);
                    orb.writeInt((int) Math.floor(px * 32.0));
                    orb.writeInt((int) Math.floor(py * 32.0));
                    orb.writeInt((int) Math.floor(pz * 32.0));
                    orb.writeShort(1);
                    session.sendToJava(orb);
                    session.trackedEntities.put(eid, new BridgeSession.TrackedEntityState(
                            eid, false, null, px, py, pz, yaw, pitch, false, invisible, nametag, showTag, Collections.emptyList()
                    ));
                    return;
                }

                // PE Lightning Bolt (93) -> Java Spawn Global Entity (0x2C, type=1)
                if (type == 93) {
                    ByteBuf bolt = alloc.buffer(20);
                    JavaVarIntCodec.writeVarInt(bolt, JavaPacketIds.PLAY_CB_SPAWN_GLOBAL_ENTITY);
                    JavaVarIntCodec.writeVarInt(bolt, javaEid);
                    bolt.writeByte(1);
                    bolt.writeInt((int) Math.floor(px * 32.0));
                    bolt.writeInt((int) Math.floor(py * 32.0));
                    bolt.writeInt((int) Math.floor(pz * 32.0));
                    session.sendToJava(bolt);
                    return;
                }

                int javaObjType = mapPeEntityTypeToJavaObject(type);
                if (javaObjType > 0) {
                    int objectData = resolveJavaObjectData(type);
                    ByteBuf obj = alloc.buffer(36);
                    JavaVarIntCodec.writeVarInt(obj, JavaPacketIds.PLAY_CB_SPAWN_OBJECT);
                    JavaVarIntCodec.writeVarInt(obj, javaEid);
                    obj.writeByte(javaObjType);
                    obj.writeInt((int) Math.floor(px * 32.0));
                    obj.writeInt((int) Math.floor(py * 32.0));
                    obj.writeInt((int) Math.floor(pz * 32.0));
                    obj.writeByte((byte) (pitch * 256.0f / 360.0f));
                    obj.writeByte((byte) (yaw * 256.0f / 360.0f));
                    obj.writeInt(objectData);
                    if (objectData > 0) {
                        obj.writeShort(clampVelocity(sx));
                        obj.writeShort(clampVelocity(sy));
                        obj.writeShort(clampVelocity(sz));
                    }
                    session.sendToJava(obj);

                    List<Integer> holoIds = !nametag.isEmpty()
                            ? spawnHologramLines(session, px, py, pz, nametag, true)
                            : Collections.emptyList();
                    session.trackedEntities.put(eid, new BridgeSession.TrackedEntityState(
                            eid, false, null, px, py, pz, yaw, pitch, false, invisible, nametag, showTag, holoIds
                    ));
                    return;
                }

                int javaMobType = mapPeEntityTypeToJava(type);
                boolean multiline = nametag.indexOf('\n') >= 0;

                ByteBuf mob = alloc.buffer(64);
                JavaVarIntCodec.writeVarInt(mob, JavaPacketIds.PLAY_CB_SPAWN_MOB);
                JavaVarIntCodec.writeVarInt(mob, javaEid);
                mob.writeByte(javaMobType);
                mob.writeInt((int) Math.floor(px * 32.0));
                mob.writeInt((int) Math.floor(py * 32.0));
                mob.writeInt((int) Math.floor(pz * 32.0));
                mob.writeByte((byte) (yaw * 256.0f / 360.0f));
                mob.writeByte((byte) (pitch * 256.0f / 360.0f));
                mob.writeByte((byte) (yaw * 256.0f / 360.0f));
                mob.writeShort(clampVelocity(sx));
                mob.writeShort(clampVelocity(sy));
                mob.writeShort(clampVelocity(sz));
                if (invisible) {
                    mob.writeByte(0); // byte flags
                    mob.writeByte(0x20);
                }
                if (!multiline && !nametag.isEmpty()) {
                    mob.writeByte((4 << 5) | 2); // CustomName
                    JavaVarIntCodec.writeString(mob, clampChars(nametag, 64));
                    mob.writeByte((0 << 5) | 3); // AlwaysShowNameTag
                    mob.writeByte(showTag ? 1 : 0);
                }
                if (Boolean.TRUE.equals(meta.baby())) {
                    mob.writeByte((0 << 5) | 12);
                    mob.writeByte(javaMobType == 54 ? 1 : -1);
                }
                mob.writeByte(0x7F);
                session.sendToJava(mob);
                sendJavaEntityHeadLook(session, javaEid, yaw);

                List<Integer> holoIds = Collections.emptyList();
                if (multiline && showTag) {
                    holoIds = spawnHologramLines(session, px, py, pz, nametag, true);
                }
                session.trackedEntities.put(eid, new BridgeSession.TrackedEntityState(
                        eid, false, null, px, py, pz, yaw, pitch, false, invisible, nametag, showTag, holoIds
                ));
            }
            case SET_ENTITY_DATA -> {
                if (in.readableBytes() < 9) {
                    return;
                }
                long eid = in.readLong();
                PeMetadata meta = PeMetadata.read(in);
                if (eid == 0L || eid == session.entityId) {
                    return;
                }
                int javaEid = session.resolveJavaEntityId(eid);
                BridgeSession.TrackedEntityState tracked = session.trackedEntities.get(eid);
                if (tracked != null) {
                    boolean nextInv = meta.flags() != null ? meta.isInvisible() : tracked.invisible();
                    String nextTag = meta.nametag() != null ? meta.nametag() : tracked.nametag();
                    boolean nextShow = meta.showNametag() != null ? meta.showNametag() : tracked.showNametag();
                    boolean becomePureHolo = tracked.pureHologram();

                    if (becomePureHolo) {
                        List<Integer> nextIds = updateOrRecreateHologramLines(
                                session, tracked, tracked.x(), tracked.y(), tracked.z(), nextTag, false
                        );
                        session.trackedEntities.put(eid, new BridgeSession.TrackedEntityState(
                                eid, tracked.isPlayer(), tracked.uuid(),
                                tracked.x(), tracked.y(), tracked.z(), tracked.yaw(), tracked.pitch(),
                                true, nextInv, nextTag, nextShow, nextIds
                        ));
                    } else if (tracked.isPlayer()) {
                        if (meta.flags() != null) {
                            sendJavaSimpleEntityFlags(session, javaEid, nextInv);
                        }
                        List<Integer> nextIds = tracked.hologramArmorStandIds();
                        if (nextTag != null && (nextTag.indexOf('\n') >= 0 || nextTag.length() > 16 || !nextIds.isEmpty())) {
                            String profileName = tracked.uuid() != null
                                    ? session.playerListProfiles.get(tracked.uuid()) : null;
                            if (profileName != null) {
                                hideJavaNametagWithTeam(session, profileName);
                            }
                            if (nextShow && !nextTag.trim().isEmpty()) {
                                nextIds = updateOrRecreateHologramLines(
                                        session, tracked, tracked.x(), tracked.y(), tracked.z(), nextTag, true
                                );
                            } else if (!nextIds.isEmpty()) {
                                destroyJavaEntities(session, nextIds);
                                nextIds = Collections.emptyList();
                            }
                        }
                        session.trackedEntities.put(eid, tracked.withMeta(nextInv, nextTag, nextShow, nextIds));
                    } else {
                        List<Integer> nextIds = tracked.hologramArmorStandIds();
                        if (nextTag != null && (nextTag.indexOf('\n') >= 0 || !nextIds.isEmpty())) {
                            sendJavaSimpleEntityFlagsAndName(session, javaEid, nextInv, "", false);
                            if (nextShow && !nextTag.trim().isEmpty()) {
                                nextIds = updateOrRecreateHologramLines(
                                        session, tracked, tracked.x(), tracked.y(), tracked.z(), nextTag, true
                                );
                            } else if (!nextIds.isEmpty()) {
                                destroyJavaEntities(session, nextIds);
                                nextIds = Collections.emptyList();
                            }
                        } else {
                            sendJavaSimpleEntityFlagsAndName(session, javaEid, nextInv, nextTag, nextShow);
                        }
                        session.trackedEntities.put(eid, tracked.withMeta(nextInv, nextTag, nextShow, nextIds));
                    }
                } else if (meta.nametag() != null || meta.flags() != null) {
                    String tag = meta.nametag() != null ? meta.nametag() : "";
                    boolean show = meta.showNametag() == null || meta.showNametag();
                    sendJavaSimpleEntityFlagsAndName(session, javaEid, meta.isInvisible(),
                            tag.indexOf('\n') >= 0 ? tag.substring(0, tag.indexOf('\n')) : tag, show);
                }
            }
            case MOB_EQUIPMENT -> {
                if (in.readableBytes() < 10) {
                    return;
                }
                long eid = in.readLong();
                ItemStack held = translatePeSlotToJava(session, ItemStack.readPeSlot(in));
                if (in.isReadable()) in.readUnsignedByte();
                if (in.isReadable()) in.readUnsignedByte();
                if (eid == 0L || eid == session.entityId) {
                    return;
                }
                BridgeSession.TrackedEntityState tracked = session.trackedEntities.get(eid);
                if (tracked != null && tracked.pureHologram()) {
                    return;
                }
                int javaEid = session.resolveJavaEntityId(eid);
                BridgeSession.SpawnedPlayerState prev = session.spawnedRemotePlayers.get(eid);
                if (prev != null) {
                    session.spawnedRemotePlayers.put(eid, prev.withHeld(held));
                }
                sendJavaEntityEquipment(session, javaEid, 0, held);
            }
            case MOB_ARMOR_EQUIPMENT -> {
                if (in.readableBytes() < 16) {
                    return;
                }
                long eid = in.readLong();
                ItemStack helmet = translatePeSlotToJava(session, ItemStack.readPeSlot(in));
                ItemStack chest = translatePeSlotToJava(session, ItemStack.readPeSlot(in));
                ItemStack legs = translatePeSlotToJava(session, ItemStack.readPeSlot(in));
                ItemStack boots = translatePeSlotToJava(session, ItemStack.readPeSlot(in));
                if (eid == 0L || eid == session.entityId) {
                    return;
                }
                BridgeSession.TrackedEntityState tracked = session.trackedEntities.get(eid);
                if (tracked != null && tracked.pureHologram()) {
                    return;
                }
                int javaEid = session.resolveJavaEntityId(eid);
                BridgeSession.SpawnedPlayerState prev = session.spawnedRemotePlayers.get(eid);
                if (prev != null) {
                    session.spawnedRemotePlayers.put(eid, prev.withArmor(helmet, chest, legs, boots));
                }
                sendJavaEntityEquipment(session, javaEid, 4, helmet);
                sendJavaEntityEquipment(session, javaEid, 3, chest);
                sendJavaEntityEquipment(session, javaEid, 2, legs);
                sendJavaEntityEquipment(session, javaEid, 1, boots);
            }
            case SPAWN_EXPERIENCE_ORB -> {
                if (in.readableBytes() < 14) {
                    return;
                }
                float px = in.readFloat();
                float py = in.readFloat();
                float pz = in.readFloat();
                int amount = in.readShort();
                ByteBuf orb = alloc.buffer(20);
                JavaVarIntCodec.writeVarInt(orb, JavaPacketIds.PLAY_CB_SPAWN_EXPERIENCE_ORB);
                JavaVarIntCodec.writeVarInt(orb, session.nextSyntheticEntityId());
                orb.writeInt((int) Math.floor(px * 32.0));
                orb.writeInt((int) Math.floor(py * 32.0));
                orb.writeInt((int) Math.floor(pz * 32.0));
                orb.writeShort(amount);
                session.sendToJava(orb);
            }
            case BLOCK_ENTITY_DATA -> {
                if (in.readableBytes() < 13) {
                    return;
                }
                int bx = in.readInt();
                int by = in.readInt();
                int bz = in.readInt();
                byte[] nbtBytes = new byte[in.readableBytes()];
                in.readBytes(nbtBytes);
                Map<String, Object> tag = PeNbtReader.readSingleCompound(nbtBytes);
                if (!tag.isEmpty()) {
                    int cx = Math.floorDiv(bx, 16);
                    int cz = Math.floorDiv(bz, 16);
                    if (!session.isChunkCached(cx, cz)) {
                        session.queuePendingBlockEntity(bx, by, bz, tag);
                    } else {
                        handlePeBlockEntityCompound(session, bx, by, bz, tag);
                    }
                }
            }
            case CLIENTBOUND_MAP_ITEM_DATA -> {
                if (in.readableBytes() < 12) {
                    return;
                }
                long peMapId = in.readLong();
                int type = in.readInt();
                if ((type & 0x08) != 0 && in.readableBytes() >= 4) {
                    int entityCount = in.readInt();
                    int skip = Math.max(0, Math.min(in.readableBytes(), entityCount * 8));
                    in.skipBytes(skip);
                }
                byte scale = 0;
                if ((type & 0x06) != 0 && in.isReadable()) {
                    scale = in.readByte();
                }
                if ((type & 0x04) != 0 && in.readableBytes() >= 4) {
                    int decCount = in.readInt();
                    for (int i = 0; i < decCount && in.isReadable(); i++) {
                        // Lookahead: if remaining bytes match exact 16-byte texture header + pixel payload, stop skipping
                        if ((type & 0x02) != 0 && looksLikeMapTextureHeader(in)) {
                            break;
                        }
                        if (in.readableBytes() >= 5) {
                            in.skipBytes(3); // rot/type, x, y
                            int labelCheck = in.getUnsignedShort(in.readerIndex());
                            if (labelCheck <= 64 && in.readableBytes() >= 2 + labelCheck + 4) {
                                in.skipBytes(2 + labelCheck + 4);
                                continue;
                            }
                        }
                        int skip = Math.min(7, in.readableBytes());
                        in.skipBytes(skip);
                    }
                }
                if ((type & 0x02) != 0 && in.readableBytes() >= 16) {
                    // Resync if decoration length differed slightly
                    if (!looksLikeMapTextureHeader(in)) {
                        int scanEnd = in.writerIndex() - 16;
                        for (int pos = in.readerIndex(); pos <= scanEnd; pos++) {
                            int w = in.getInt(pos);
                            int h = in.getInt(pos + 4);
                            int xo = in.getInt(pos + 8);
                            int yo = in.getInt(pos + 12);
                            if (w > 0 && w <= 128 && h > 0 && h <= 128
                                    && xo >= 0 && yo >= 0 && xo + w <= 128 && yo + h <= 128
                                    && in.writerIndex() - (pos + 16) == w * h * 4) {
                                in.readerIndex(pos);
                                break;
                            }
                        }
                    }
                    int width = in.readInt();
                    int height = in.readInt();
                    int xOffset = in.readInt();
                    int yOffset = in.readInt();
                    if (width > 0 && height > 0 && width <= 128 && height <= 128
                            && xOffset >= 0 && yOffset >= 0 && xOffset < 128 && yOffset < 128
                            && in.readableBytes() >= width * height * 4) {
                        byte[] rawPixels = new byte[width * height * 4];
                        in.readBytes(rawPixels);

                        // Strictly clamp region inside 128x128 so Java 1.8.8 MapData.updateMPMapData never AIOOBEs
                        int safeW = Math.min(width, 128 - xOffset);
                        int safeH = Math.min(height, 128 - yOffset);
                        byte[] boundedRaw = (safeW == width && safeH == height)
                                ? rawPixels
                                : cropPeMapPixels(rawPixels, width, safeW, safeH);

                        byte[] javaColors = MapColorPalette.convertPePixelsToJava(boundedRaw, safeW, safeH);
                        handleTranslatedMapPayload(session, peMapId, scale, safeW, safeH, xOffset, yOffset, javaColors);
                    }
                }
            }
            case MOVE_ENTITY -> {
                if (ver == PeProtocolVersion.MCPE_0_14) {
                    int count = in.readInt();
                    for (int i = 0; i < count && in.readableBytes() >= 32; i++) {
                        long eid = in.readLong();
                        float px = in.readFloat();
                        float py = in.readFloat();
                        float pz = in.readFloat();
                        float yaw = in.readFloat();
                        float headYaw = in.readFloat();
                        float pitch = in.readFloat();
                        if (eid == 0L || eid == session.entityId) {
                            continue;
                        }
                        int javaEid = session.resolveJavaEntityId(eid);
                        BridgeSession.TrackedEntityState tracked = session.trackedEntities.get(eid);
                        BridgeSession.SpawnedPlayerState prevPlayer = session.spawnedRemotePlayers.get(eid);
                        boolean isPlayer = (tracked != null && tracked.isPlayer()) || prevPlayer != null;
                        double feetY = resolveRemoteMoveEntityFeetY(session, isPlayer, tracked, prevPlayer, py);
                        if (prevPlayer != null) {
                            session.spawnedRemotePlayers.put(eid, prevPlayer.withPos(px, feetY, pz, yaw, headYaw, pitch));
                        }
                        if (tracked != null) {
                            session.trackedEntities.put(eid, tracked.withPos(px, feetY, pz, yaw, pitch));
                            if (!tracked.pureHologram()) {
                                sendJavaEntityTeleport(session, javaEid, px, feetY, pz, yaw, pitch);
                                sendJavaEntityHeadLook(session, javaEid, headYaw);
                            }
                            teleportHologramLines(session, tracked, px, feetY, pz, true);
                        } else {
                            sendJavaEntityTeleport(session, javaEid, px, feetY, pz, yaw, pitch);
                            sendJavaEntityHeadLook(session, javaEid, headYaw);
                        }
                    }
                } else if (in.readableBytes() >= 23) {
                    long eid = in.readLong();
                    float px = in.readFloat();
                    float py = in.readFloat();
                    float pz = in.readFloat();
                    float pitch = (in.readUnsignedByte()) * (360.0f / 256.0f);
                    float yaw = (in.readUnsignedByte()) * (360.0f / 256.0f);
                    float headYaw = (in.readUnsignedByte()) * (360.0f / 256.0f);
                    if (eid == 0L || eid == session.entityId) {
                        break;
                    }
                    int javaEid = session.resolveJavaEntityId(eid);
                    BridgeSession.TrackedEntityState tracked = session.trackedEntities.get(eid);
                    BridgeSession.SpawnedPlayerState prevPlayer = session.spawnedRemotePlayers.get(eid);
                    boolean isPlayer = (tracked != null && tracked.isPlayer()) || prevPlayer != null;
                    double feetY = resolveRemoteMoveEntityFeetY(session, isPlayer, tracked, prevPlayer, py);
                    if (prevPlayer != null) {
                        session.spawnedRemotePlayers.put(eid, prevPlayer.withPos(px, feetY, pz, yaw, headYaw, pitch));
                    }
                    if (tracked != null) {
                        session.trackedEntities.put(eid, tracked.withPos(px, feetY, pz, yaw, pitch));
                        if (!tracked.pureHologram()) {
                            sendJavaEntityTeleport(session, javaEid, px, feetY, pz, yaw, pitch);
                            sendJavaEntityHeadLook(session, javaEid, headYaw);
                        }
                        teleportHologramLines(session, tracked, px, feetY, pz, true);
                    } else {
                        sendJavaEntityTeleport(session, javaEid, px, feetY, pz, yaw, pitch);
                        sendJavaEntityHeadLook(session, javaEid, headYaw);
                    }
                }
            }
            case REMOVE_ENTITY, REMOVE_PLAYER -> {
                long eid = in.readLong();
                if (eid == 0L || eid == session.entityId) {
                    return;
                }
                int javaEid = session.resolveJavaEntityId(eid);
                session.unbindJavaEntityId(eid);
                session.spawnedRemotePlayers.remove(eid);
                UUID removedJavaUuid = session.unbindEntityUuidMapping(eid);
                if (removedJavaUuid != null && !session.javaUuidOwnerEntityId.containsKey(removedJavaUuid)) {
                    session.skinLookupInFlight.remove(removedJavaUuid);
                    session.pendingSkinRefreshSet.remove(removedJavaUuid);
                    if (session.pendingPlayerListRemovals.remove(removedJavaUuid)) {
                        session.playerListProfiles.remove(removedJavaUuid);
                        session.playerDisplayNames.remove(removedJavaUuid);
                        session.resolvedPlayerSkins.remove(removedJavaUuid);
                        session.lastSentPlayerTextureValue.remove(removedJavaUuid);
                        sendJavaPlayerListRemove(session, removedJavaUuid);
                    }
                }
                BridgeSession.TrackedEntityState tracked = session.trackedEntities.remove(eid);
                List<Integer> toDestroy = new ArrayList<>();
                if (tracked == null || !tracked.pureHologram()) {
                    toDestroy.add(javaEid);
                }
                if (tracked != null && !tracked.hologramArmorStandIds().isEmpty()) {
                    toDestroy.addAll(tracked.hologramArmorStandIds());
                }
                destroyJavaEntities(session, toDestroy);
            }
            case CRAFTING_DATA -> session.recipeRegistry.clearDynamicAndLoad(in, session.blockTranslator);
            case CONTAINER_OPEN -> {
                int windowId = in.readUnsignedByte();
                int type = in.readUnsignedByte();
                int slots = in.readUnsignedShort();
                InventoryWindow.WindowType winType = switch (type) {
                    case 1 -> InventoryWindow.WindowType.CRAFTING_TABLE;
                    case 2 -> InventoryWindow.WindowType.FURNACE;
                    case 3 -> InventoryWindow.WindowType.ENCHANTING_TABLE;
                    case 4 -> InventoryWindow.WindowType.BREWING_STAND;
                    case 5 -> InventoryWindow.WindowType.ANVIL;
                    case 6 -> InventoryWindow.WindowType.DISPENSER;
                    case 8 -> InventoryWindow.WindowType.HOPPER;
                    default -> slots > 27
                            ? InventoryWindow.WindowType.CHEST_54
                            : InventoryWindow.WindowType.CHEST_27;
                };
                session.inventoryWindow.openContainer(windowId, winType, false);
                sendJavaOpenWindow(session, windowId, winType, slots);
            }
            case CONTAINER_CLOSE -> {
                int windowId = in.readUnsignedByte();
                session.inventoryWindow.closeActiveContainer();
                ByteBuf close = alloc.buffer(4);
                JavaVarIntCodec.writeVarInt(close, JavaPacketIds.PLAY_CB_CLOSE_WINDOW);
                close.writeByte(windowId);
                session.sendToJava(close);
            }
            case CONTAINER_SET_DATA -> {
                if (in.readableBytes() < 5) {
                    return;
                }
                int windowId = in.readUnsignedByte();
                int property = in.readShort();
                int value = in.readShort();
                ByteBuf prop = alloc.buffer(8);
                JavaVarIntCodec.writeVarInt(prop, JavaPacketIds.PLAY_CB_WINDOW_PROPERTY);
                prop.writeByte(windowId);
                prop.writeShort(property);
                prop.writeShort(value);
                session.sendToJava(prop);
            }
            case CONTAINER_SET_SLOT -> {
                int windowId = in.readUnsignedByte();
                int slot = in.readUnsignedShort();
                in.readUnsignedShort(); // hotbarSlot
                ItemStack stack = translatePeSlotToJava(session, ItemStack.readPeSlot(in));
                if ((windowId == 0 || windowId == 0x78) && session.inventoryWindow.hasVirtualCraftOrCursorItems()) {
                    // Track PE server state in shadow without clobbering active Java craft grid / cursor
                    session.inventoryWindow.setPeShadowSlotOnly(windowId, slot, stack);
                    return;
                }
                session.inventoryWindow.setSlotFromPe(windowId, slot, stack);

                if (windowId == 0x78 && slot < 4) {
                    sendJavaSetSlot(session, 0, 5 + slot, stack);
                } else {
                    int javaSlot = (windowId == 0 && slot < 9) ? (36 + slot) : slot;
                    sendJavaSetSlot(session, windowId, javaSlot, stack);
                }
            }
            case CONTAINER_SET_CONTENT -> {
                int windowId = in.readUnsignedByte();
                int count = in.readUnsignedShort();
                List<ItemStack> items = new ArrayList<>(count);
                for (int i = 0; i < count; i++) {
                    items.add(translatePeSlotToJava(session, ItemStack.readPeSlot(in)));
                }
                if (windowId == 0) {
                    List<Integer> peHotbar = new ArrayList<>(9);
                    if (in.readableBytes() >= 2) {
                        int hotbarCount = in.readUnsignedShort();
                        for (int i = 0; i < hotbarCount && in.readableBytes() >= 4; i++) {
                            peHotbar.add(in.readInt());
                        }
                    }
                    // Map PE inventory slots into Java main+hotbar
                    if (items.size() >= 36) {
                        session.inventoryWindow.setPlayerMainInventoryFromPe(items.subList(0, 36));
                    } else {
                        session.inventoryWindow.setPlayerMainInventoryFromPe(items);
                    }
                    if (!session.inventoryWindow.hasVirtualCraftOrCursorItems()) {
                        sendJavaWindowItems(session, 0);
                    }
                    // Immediately sync active hotbar slot +9 so server knows our itemInHand on join
                    sendPeMobEquipment(session, session.inventoryWindow.getHeldHotbarSlot());
                } else if (windowId == 0x78) {
                    session.inventoryWindow.setArmorFromPe(items);
                    if (!session.inventoryWindow.hasVirtualCraftOrCursorItems()) {
                        sendJavaWindowItems(session, 0);
                    }
                } else if (windowId == session.inventoryWindow.getActiveWindowId()) {
                    for (int i = 0; i < items.size(); i++) {
                        session.inventoryWindow.setSlotFromPe(windowId, i, items.get(i));
                    }
                    sendJavaWindowItems(session, windowId);
                }
            }
            default -> {
                // Ignore unsupported decorative PE packets safely
            }
        }
    }

    private static void readAndForwardSingleBlockUpdate(BridgeSession session, ByteBufAllocator alloc, ByteBuf in) {
        int bx = in.readInt();
        int bz = in.readInt();
        int by = in.readUnsignedByte();
        int blockId = in.readUnsignedByte();
        int flagsAndData = in.readUnsignedByte();
        int blockData = flagsAndData & 0x0F;

        session.updateCachedBlock(bx, by, bz, blockId, blockData);
        if (blockId != 199) {
            long posKey = BridgeSession.blockPosKey(bx, by, bz);
            session.itemFrameFacings.remove(posKey);
            session.itemFramePeMapIds.remove(posKey);
            session.spawnedItemFrameMetadata.remove(posKey);
            session.pendingItemFrameUpdates.remove(posKey);
            Integer frameEid = session.itemFrameEntities.remove(posKey);
            if (frameEid != null) {
                destroyJavaEntities(session, List.of(frameEid));
            }
        }

        BlockPaletteTranslator.MappedState mapped = session.blockTranslator.peBlockToJava(blockId, blockData);
        ByteBuf pkt = alloc.buffer(16);
        JavaVarIntCodec.writeVarInt(pkt, JavaPacketIds.PLAY_CB_BLOCK_CHANGE);
        pkt.writeLong(JavaVarIntCodec.encodePosition(bx, by, bz));
        JavaVarIntCodec.writeVarInt(pkt, mapped.toJavaPacked());
        session.sendToJava(pkt);
    }

    // =========================================================================
    // Java 1.8.8 (Protocol 47) -> PE 0.14.3 (p70)
    // =========================================================================

    public static void handleJavaPlayPacket(BridgeSession session, ByteBuf in) {
        if (!in.isReadable()) {
            return;
        }
        int pid = JavaVarIntCodec.readVarInt(in);
        PeProtocolVersion ver = session.peVersion;
        ByteBufAllocator alloc = session.javaChannel.alloc();

        switch (pid) {
            case JavaPacketIds.PLAY_SB_CHAT_MESSAGE -> {
                String msg = JavaVarIntCodec.readString(in, 100);
                ByteBuf text = alloc.buffer(16 + msg.length() * 3);
                text.writeByte(PePacketIds.wireId(ver, LogicalPacket.TEXT));
                text.writeByte(1); // TYPE_CHAT
                writePeString(text, session.username);
                writePeString(text, msg);
                session.sendToPe(text, true);
            }
            case JavaPacketIds.PLAY_SB_PLAYER -> session.onGround = in.readBoolean();
            case JavaPacketIds.PLAY_SB_PLAYER_POSITION -> {
                double nx = in.readDouble();
                double ny = in.readDouble();
                double nz = in.readDouble();
                boolean ng = in.readBoolean();
                if (session.pendingInitialPosLook) {
                    return;
                }
                session.x = nx;
                session.y = ny;
                session.z = nz;
                session.onGround = ng;
                sendPeMovePlayer(session);
            }
            case JavaPacketIds.PLAY_SB_PLAYER_LOOK -> {
                session.yaw = in.readFloat();
                session.pitch = in.readFloat();
                session.onGround = in.readBoolean();
                if (!session.pendingInitialPosLook) {
                    sendPeMovePlayer(session);
                }
            }
            case JavaPacketIds.PLAY_SB_PLAYER_POS_LOOK -> {
                double nx = in.readDouble();
                double ny = in.readDouble();
                double nz = in.readDouble();
                float nyaw = in.readFloat();
                float npitch = in.readFloat();
                boolean ng = in.readBoolean();
                if (session.pendingInitialPosLook) {
                    return;
                }
                session.x = nx;
                session.y = ny;
                session.z = nz;
                session.yaw = nyaw;
                session.pitch = npitch;
                session.onGround = ng;
                sendPeMovePlayer(session);
            }
            case JavaPacketIds.PLAY_SB_PLAYER_DIGGING -> {
                int status = in.readUnsignedByte();
                int[] pos = JavaVarIntCodec.decodePosition(in.readLong());
                int face = in.readUnsignedByte();

                if (status == 5) {
                    session.cancelPendingEat();
                    ByteBuf rel = alloc.buffer(29);
                    rel.writeByte(PePacketIds.wireId(ver, LogicalPacket.PLAYER_ACTION));
                    rel.writeLong(session.entityId);
                    rel.writeInt(5); // ACTION_RELEASE_ITEM
                    rel.writeInt(0);
                    rel.writeInt(0);
                    rel.writeInt(0);
                    rel.writeInt(255);
                    session.sendToPe(rel, true);
                } else if (status == 3 || status == 4) {
                    // Drop entire stack (3) or single item (4) in-world
                    ItemStack heldJava = session.inventoryWindow.getHeldItem();
                    if (!heldJava.isEmpty()) {
                        int dropAmt = (status == 3) ? heldJava.count() : 1;
                        ItemStack dropPe = heldJava.withCount(dropAmt).toPeCompatible(session.blockTranslator, ver);
                        ByteBuf drop = alloc.buffer(24);
                        drop.writeByte(PePacketIds.wireId(ver, LogicalPacket.DROP_ITEM));
                        drop.writeByte(0);
                        ItemStack.writePeSlot(drop, dropPe);
                        session.sendToPe(drop, true);

                        ItemStack remaining = heldJava.withCount(heldJava.count() - dropAmt);
                        session.inventoryWindow.setPlayerSlotFromJava(36 + session.inventoryWindow.getHeldHotbarSlot(), remaining);
                    }
                } else if (status == 0 || status == 1 || status == 2) {
                    int action = switch (status) {
                        case 0 -> 0;
                        case 1 -> 1;
                        default -> 2;
                    };
                    ByteBuf act = alloc.buffer(29);
                    act.writeByte(PePacketIds.wireId(ver, LogicalPacket.PLAYER_ACTION));
                    act.writeLong(session.entityId);
                    act.writeInt(action);
                    act.writeInt(pos[0]);
                    act.writeInt(pos[1]);
                    act.writeInt(pos[2]);
                    act.writeInt(face);
                    session.sendToPe(act, true);

                    // Creative (gamemode 1) in Java 1.8.8 insta-breaks blocks with status=0 and never sends status=2.
                    // Send REMOVE_BLOCK immediately so server-side BlockBreakEvent & spawn protection repair work in GM 1!
                    if (status == 2 || (status == 0 && session.gamemode == 1)) {
                        ByteBuf rem = alloc.buffer(18);
                        rem.writeByte(PePacketIds.wireId(ver, LogicalPacket.REMOVE_BLOCK));
                        rem.writeLong(session.entityId);
                        rem.writeInt(pos[0]);
                        rem.writeInt(pos[2]);
                        rem.writeByte(pos[1]);
                        session.sendToPe(rem, true);
                    }
                }
            }
            case JavaPacketIds.PLAY_SB_USE_ENTITY -> {
                int targetEid = JavaVarIntCodec.readVarInt(in);
                int type = JavaVarIntCodec.readVarInt(in); // 0=INTERACT, 1=ATTACK, 2=INTERACT_AT
                long targetPeEid = session.resolvePeEntityId(targetEid);
                boolean isHologramArmorStand = false;
                for (BridgeSession.TrackedEntityState tracked : session.trackedEntities.values()) {
                    if (!tracked.pureHologram() && tracked.hologramArmorStandIds().contains(targetEid)) {
                        targetPeEid = tracked.peEntityId();
                        isHologramArmorStand = true;
                        break;
                    }
                }
                if (type == 2 && !isHologramArmorStand) {
                    // Java 1.8.8 always follows INTERACT_AT with INTERACT (0) on non-ArmorStands
                    return;
                }
                int peAction = (type == 1) ? 2 : 1; // 2=LEFT_CLICK/ATTACK, 1=RIGHT_CLICK/INTERACT
                ByteBuf interact = alloc.buffer(10);
                interact.writeByte(PePacketIds.wireId(ver, LogicalPacket.INTERACT));
                interact.writeByte(peAction);
                interact.writeLong(targetPeEid);
                session.sendToPe(interact, true);
            }
            case JavaPacketIds.PLAY_SB_PLAYER_BLOCK_PLACEMENT -> {
                int[] pos = JavaVarIntCodec.decodePosition(in.readLong());
                int face = in.readUnsignedByte();
                ItemStack rawJavaHeld = ItemStack.readJavaSlot(in);
                ItemStack held = rawJavaHeld.toPeCompatible(session.blockTranslator, ver);
                float fx = in.readableBytes() >= 1 ? (in.readUnsignedByte() / 16.0f) : 0.0f;
                float fy = in.readableBytes() >= 1 ? (in.readUnsignedByte() / 16.0f) : 0.0f;
                float fz = in.readableBytes() >= 1 ? (in.readUnsignedByte() / 16.0f) : 0.0f;

                boolean consumable = isConsumableFoodOrDrink(rawJavaHeld.id())
                        || isConsumableFoodOrDrink(held.id())
                        || isConsumableFoodOrDrink(session.inventoryWindow.getHeldItem().id());

                // Ensure PocketMine knows exact itemInHand (hotbarSlot + 9) before eating or placing
                if (consumable || face == 255) {
                    sendPeMobEquipment(session, session.inventoryWindow.getHeldHotbarSlot());
                }

                // Check if right-clicking a Crafting Table (58) or Stonecutter (245) when not sneaking
                boolean isCraftingTable = (face >= 0 && face <= 5) && !session.sneaking
                        && isCraftingTableBlock(session, pos[0], pos[1], pos[2]);

                // Optimistically cache self-placed blocks (e.g., Crafting Table 58) so instant click works
                if (!isCraftingTable && face >= 0 && face <= 5 && !held.isEmpty() && held.id() > 0 && held.id() < 256) {
                    int[] placed = offsetByFace(pos[0], pos[1], pos[2], face);
                    session.updateCachedBlock(placed[0], placed[1], placed[2], held.id(), held.damage());
                }

                ByteBuf use = alloc.buffer(52);
                use.writeByte(PePacketIds.wireId(ver, LogicalPacket.USE_ITEM));
                use.writeInt(pos[0]);
                use.writeInt(pos[1]);
                use.writeInt(pos[2]);
                use.writeByte(face);
                use.writeFloat(fx);
                use.writeFloat(fy);
                use.writeFloat(fz);
                use.writeFloat((float) session.x);
                use.writeFloat((float) session.y);
                use.writeFloat((float) session.z);
                if (ver == PeProtocolVersion.MCPE_0_15) {
                    use.writeInt(session.inventoryWindow.getHeldHotbarSlot());
                }
                ItemStack.writePeSlot(use, held);
                session.sendToPe(use, true);

                if (isCraftingTable) {
                    int winId = session.nextSyntheticWindowId();
                    session.inventoryWindow.openContainer(winId, InventoryWindow.WindowType.CRAFTING_TABLE, true);
                    sendJavaOpenWindow(session, winId, InventoryWindow.WindowType.CRAFTING_TABLE, 0);
                    sendJavaWindowItems(session, winId);
                    return;
                }

                if (consumable) {
                    if (face != 255) {
                        ByteBuf eatStart = alloc.buffer(52);
                        eatStart.writeByte(PePacketIds.wireId(ver, LogicalPacket.USE_ITEM));
                        eatStart.writeInt(0);
                        eatStart.writeInt(0);
                        eatStart.writeInt(0);
                        eatStart.writeByte(0xFF);
                        eatStart.writeFloat(0.0f);
                        eatStart.writeFloat(0.0f);
                        eatStart.writeFloat(0.0f);
                        eatStart.writeFloat((float) session.x);
                        eatStart.writeFloat((float) session.y);
                        eatStart.writeFloat((float) session.z);
                        if (ver == PeProtocolVersion.MCPE_0_15) {
                            eatStart.writeInt(session.inventoryWindow.getHeldHotbarSlot());
                        }
                        ItemStack.writePeSlot(eatStart, held);
                        session.sendToPe(eatStart, true);
                    }
                    scheduleEatCompletion(session, held.isEmpty() ? session.inventoryWindow.getHeldItem().id() : held.id());
                }
            }
            case JavaPacketIds.PLAY_SB_HELD_ITEM_CHANGE -> {
                session.cancelPendingEat();
                int slot = in.readShort();
                session.inventoryWindow.setHeldHotbarSlot(slot);
                sendPeMobEquipment(session, session.inventoryWindow.getHeldHotbarSlot());
            }
            case JavaPacketIds.PLAY_SB_CLICK_WINDOW -> {
                int windowId = in.readUnsignedByte();
                int slot = in.readShort();
                int button = in.readByte();
                short actionNumber = in.readShort();
                int mode = in.readByte();
                ItemStack clicked = ItemStack.readJavaSlot(in);

                InventoryWindow.ClickOutcome outcome = session.inventoryWindow
                        .handleJavaClick(windowId, slot, button, mode, clicked);

                ByteBuf confirm = alloc.buffer(6);
                JavaVarIntCodec.writeVarInt(confirm, JavaPacketIds.PLAY_CB_CONFIRM_TRANSACTION);
                confirm.writeByte(windowId);
                confirm.writeShort(actionNumber);
                confirm.writeBoolean(outcome.accepted());
                session.sendToJava(confirm);

                if (!outcome.accepted()) {
                    sendJavaWindowItems(session, windowId);
                    sendJavaCursorSlot(session);
                    return;
                }

                if (outcome.inProgressDrag()) {
                    return;
                }

                if (outcome.crafted() && outcome.matchedRecipe() != null) {
                    sendPeCraftingEvent(session, windowId, outcome.matchedRecipe(), outcome.craftInputs());
                } else {
                    flushPendingPeInventoryDiffs(session);
                }

                List<Integer> dirty = outcome.dirtySlots();
                if (dirty != null && !dirty.isEmpty()) {
                    Set<Integer> uniqueDirty = new LinkedHashSet<>(dirty);
                    if (uniqueDirty.size() <= 10) {
                        ItemStack[] winSlots = session.inventoryWindow.getWindowSlots(windowId);
                        for (int dirtySlot : uniqueDirty) {
                            if (dirtySlot >= 0 && dirtySlot < winSlots.length) {
                                sendJavaSetSlot(session, windowId, dirtySlot, winSlots[dirtySlot]);
                            }
                        }
                    } else {
                        sendJavaWindowItems(session, windowId);
                    }
                }
                sendJavaCursorSlot(session);
            }
            case JavaPacketIds.PLAY_SB_CLOSE_WINDOW -> {
                int windowId = in.readUnsignedByte();
                if (windowId == 0) {
                    session.inventoryWindow.returnPlayerCraftAndCursorToStorage();
                    flushPendingPeInventoryDiffs(session);
                    sendJavaWindowItems(session, 0);
                } else if (windowId == session.inventoryWindow.getActiveWindowId()) {
                    boolean synthetic = session.inventoryWindow.isSyntheticActiveWindow();
                    session.inventoryWindow.closeActiveContainer();
                    session.inventoryWindow.returnPlayerCraftAndCursorToStorage();
                    if (!synthetic) {
                        ByteBuf close = alloc.buffer(2);
                        close.writeByte(PePacketIds.wireId(ver, LogicalPacket.CONTAINER_CLOSE));
                        close.writeByte(windowId);
                        session.sendToPe(close, true);
                    }
                    flushPendingPeInventoryDiffs(session);
                    sendJavaWindowItems(session, 0);
                } else {
                    session.inventoryWindow.setCursorItem(ItemStack.EMPTY);
                    flushPendingPeInventoryDiffs(session);
                }
                sendJavaCursorSlot(session);
            }
            case JavaPacketIds.PLAY_SB_ANIMATION -> {
                ByteBuf anim = alloc.buffer(10);
                anim.writeByte(PePacketIds.wireId(ver, LogicalPacket.ANIMATE));
                anim.writeByte(1);
                anim.writeLong(session.entityId);
                session.sendToPe(anim, false);
            }
            case JavaPacketIds.PLAY_SB_ENTITY_ACTION -> {
                JavaVarIntCodec.readVarInt(in); // eid
                int actionId = JavaVarIntCodec.readVarInt(in);
                JavaVarIntCodec.readVarInt(in); // jumpBoost
                int peAction = -1;
                switch (actionId) {
                    case 0 -> { session.sneaking = true; peAction = 11; }
                    case 1 -> { session.sneaking = false; peAction = 12; }
                    case 3 -> { session.sprinting = true; peAction = 9; }
                    case 4 -> { session.sprinting = false; peAction = 10; }
                    default -> { }
                }
                if (peAction >= 0) {
                    ByteBuf act = alloc.buffer(29);
                    act.writeByte(PePacketIds.wireId(ver, LogicalPacket.PLAYER_ACTION));
                    act.writeLong(session.entityId);
                    act.writeInt(peAction);
                    act.writeInt(0);
                    act.writeInt(0);
                    act.writeInt(0);
                    act.writeInt(0);
                    session.sendToPe(act, true);
                }
            }
            case JavaPacketIds.PLAY_SB_CREATIVE_INVENTORY_ACTION -> {
                int slot = in.readShort();
                ItemStack item = ItemStack.readJavaSlot(in);
                if (slot >= 0 && slot < 45) {
                    if (session.inventoryWindow.hasVirtualCraftOrCursorItems()) {
                        session.inventoryWindow.returnPlayerCraftAndCursorToStorage();
                    }
                    if (slot >= 5 && slot <= 8 && !item.isEmpty() && !InventoryWindow.isValidArmorForSlot(slot, item.id())) {
                        sendJavaSetSlot(session, 0, slot, session.inventoryWindow.getWindowSlots(0)[slot]);
                        return;
                    }
                    session.inventoryWindow.setPlayerSlotFromJava(slot, item);
                    flushPendingPeInventoryDiffs(session);
                    if (slot == 36 + session.inventoryWindow.getHeldHotbarSlot()) {
                        sendPeMobEquipment(session, session.inventoryWindow.getHeldHotbarSlot());
                    }
                }
            }
            case JavaPacketIds.PLAY_SB_CLIENT_STATUS -> {
                int action = JavaVarIntCodec.readVarInt(in);
                if (action == 0) {
                    session.clientRequestedRespawn = true;
                    session.awaitingRespawn = true;
                    ByteBuf resp = alloc.buffer(13);
                    resp.writeByte(PePacketIds.wireId(ver, LogicalPacket.RESPAWN));
                    resp.writeFloat((float) session.x);
                    resp.writeFloat((float) session.y);
                    resp.writeFloat((float) session.z);
                    session.sendToPe(resp, true);
                    scheduleRespawnCompletionFallback(session, 1200);
                }
            }
            default -> {
                // Keep-alive and client-settings handled in JavaServerHandler / no-op
            }
        }
    }

    public static void refreshSelfTabSkin(BridgeSession session) {
        if (!session.javaChannel.isActive()) {
            return;
        }
        sendJavaPlayerListRemove(session, session.uuid);
        sendJavaPlayerListAdd(
                session,
                session.uuid,
                session.username,
                session.username,
                session.gamemode,
                session.mojangTextureValue,
                session.mojangTextureSignature
        );
    }

    public static ByteBuf encodePeLoginPacket(ByteBufAllocator alloc, BridgeSession session) {
        PeProtocolVersion ver = session.peVersion;
        int protocolNumber = session.config.resolvePeProtocolNumber(ver);
        if (ver == PeProtocolVersion.MCPE_0_15) {
            return encodePe015LoginPacket(alloc, session, protocolNumber);
        }
        return encodePe014LoginPacket(alloc, session, protocolNumber);
    }

    private static ByteBuf encodePe014LoginPacket(ByteBufAllocator alloc, BridgeSession session, int protocolNumber) {
        ByteBuf pkt = alloc.buffer(256);
        pkt.writeByte(PePacketIds.LOGIN_PACKET);
        writePeString(pkt, session.username);
        pkt.writeInt(protocolNumber);
        pkt.writeInt(protocolNumber);
        pkt.writeLong(session.uuid.getLeastSignificantBits());
        pkt.writeLong(session.uuid.getMostSignificantBits());
        pkt.writeLong(session.uuid.getLeastSignificantBits());
        writePeString(pkt, session.config.targetHost() + ":" + session.config.targetPort());
        writePeString(pkt, "");
        String skinId = (session.peSkinId != null && !session.peSkinId.isEmpty()) ? session.peSkinId : "Standard_Custom";
        byte[] skinData = (session.peSkinData != null && session.peSkinData.length > 0)
                ? session.peSkinData : SkinService.createOpaqueSteveRgba();
        writePeString(pkt, skinId);
        pkt.writeShort(skinData.length);
        pkt.writeBytes(skinData);
        return pkt;
    }

    private static ByteBuf encodePe015LoginPacket(ByteBufAllocator alloc, BridgeSession session, int protocolNumber) {
        Base64.Encoder b64Url = Base64.getUrlEncoder().withoutPadding();
        String headerJson = "{\"alg\":\"ES384\",\"x5u\":\"\"}";
        String headerB64 = b64Url.encodeToString(headerJson.getBytes(StandardCharsets.UTF_8));

        long nowSec = System.currentTimeMillis() / 1000L;
        JsonObject extraData = new JsonObject();
        extraData.addProperty("displayName", session.username);
        extraData.addProperty("identity", session.uuid.toString());
        extraData.addProperty("XUID", "");

        JsonObject identityClaims = new JsonObject();
        identityClaims.addProperty("nbf", nowSec - 60);
        identityClaims.addProperty("exp", nowSec + 86400);
        identityClaims.addProperty("identityPublicKey", "");
        identityClaims.add("extraData", extraData);

        String identityJwt = headerB64 + "."
                + b64Url.encodeToString(identityClaims.toString().getBytes(StandardCharsets.UTF_8)) + ".";

        JsonArray chainArray = new JsonArray();
        chainArray.add(identityJwt);
        JsonObject chainWrapper = new JsonObject();
        chainWrapper.add("chain", chainArray);
        byte[] chainJsonBytes = chainWrapper.toString().getBytes(StandardCharsets.UTF_8);

        String skinId = (session.peSkinId != null && !session.peSkinId.isEmpty()) ? session.peSkinId : "Standard_Custom";
        byte[] skinData = (session.peSkinData != null && session.peSkinData.length > 0)
                ? session.peSkinData : SkinService.createOpaqueSteveRgba();
        JsonObject skinClaims = new JsonObject();
        skinClaims.addProperty("ClientRandomId", session.uuid.getLeastSignificantBits());
        skinClaims.addProperty("ServerAddress", session.config.targetHost() + ":" + session.config.targetPort());
        skinClaims.addProperty("SkinId", skinId);
        skinClaims.addProperty("SkinData", Base64.getEncoder().encodeToString(skinData));

        byte[] skinJwtBytes = (headerB64 + "."
                + b64Url.encodeToString(skinClaims.toString().getBytes(StandardCharsets.UTF_8)) + ".")
                .getBytes(StandardCharsets.UTF_8);

        ByteBuf inner = Unpooled.buffer(8 + chainJsonBytes.length + skinJwtBytes.length);
        byte[] rawInner;
        try {
            inner.writeIntLE(chainJsonBytes.length);
            inner.writeBytes(chainJsonBytes);
            inner.writeIntLE(skinJwtBytes.length);
            inner.writeBytes(skinJwtBytes);
            rawInner = new byte[inner.readableBytes()];
            inner.readBytes(rawInner);
        } finally {
            inner.release();
        }

        Deflater deflater = new Deflater(7);
        byte[] compressed;
        try {
            deflater.setInput(rawInner);
            deflater.finish();
            byte[] tmp = new byte[rawInner.length + 128];
            int written = deflater.deflate(tmp);
            compressed = Arrays.copyOf(tmp, written);
        } finally {
            deflater.end();
        }

        ByteBuf pkt = alloc.buffer(9 + compressed.length);
        pkt.writeByte(PePacketIds.P84_LOGIN_PACKET);
        pkt.writeInt(protocolNumber);
        pkt.writeInt(compressed.length);
        pkt.writeBytes(compressed);
        return pkt;
    }

    public static double peEyeToFeetY(float peEyeY) {
        double feet = (double) (peEyeY - PE_EYE_OFFSET_F);
        return snapFeetPrecision(feet);
    }

    public static double snapFeetPrecision(double feetY) {
        double grid = Math.round(feetY * 64.0) / 64.0;
        if (feetY < grid && (grid - feetY) <= 2.5e-4) {
            return grid;
        }
        return feetY;
    }

    private static double resolveRemoteMoveEntityFeetY(
            BridgeSession session,
            boolean isPlayer,
            BridgeSession.TrackedEntityState tracked,
            BridgeSession.SpawnedPlayerState prevPlayer,
            float py
    ) {
        if (!isPlayer) {
            return py;
        }
        Boolean usesEye = session.moveEntityUsesEyeOffset;
        if (usesEye == null) {
            Double prevFeetY = prevPlayer != null ? prevPlayer.y() : (tracked != null ? tracked.y() : null);
            if (prevFeetY != null) {
                double candidateFeet = snapFeetPrecision(py);
                double candidateEyeToFeet = peEyeToFeetY(py);
                double errAsFeet = Math.abs(candidateFeet - prevFeetY);
                double errAsEye = Math.abs(candidateEyeToFeet - prevFeetY);
                if (errAsEye + 0.5 < errAsFeet) {
                    session.moveEntityUsesEyeOffset = Boolean.TRUE;
                    return candidateEyeToFeet;
                }
                if (errAsFeet + 0.5 < errAsEye) {
                    session.moveEntityUsesEyeOffset = Boolean.FALSE;
                    return candidateFeet;
                }
            }
            return snapFeetPrecision(py);
        }
        return Boolean.TRUE.equals(usesEye) ? peEyeToFeetY(py) : snapFeetPrecision(py);
    }

    private static void scheduleFallbackPosLook(BridgeSession session) {
        scheduleFallbackPosLook(session, 3500);
    }

    private static void scheduleFallbackPosLook(BridgeSession session, long delayMs) {
        session.cancelPendingPosLook();
        session.pendingPosLookTask = session.javaChannel.eventLoop().schedule(() -> {
            if (session.javaChannel.isActive() && session.pendingInitialPosLook) {
                flushInitialPosLook(session);
            }
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    private static boolean isSpawnFootprintCached(BridgeSession session) {
        int minCx = Math.floorDiv((int) Math.floor(session.x - 0.3), 16);
        int maxCx = Math.floorDiv((int) Math.floor(session.x + 0.3), 16);
        int minCz = Math.floorDiv((int) Math.floor(session.z - 0.3), 16);
        int maxCz = Math.floorDiv((int) Math.floor(session.z + 0.3), 16);
        for (int cx = minCx; cx <= maxCx; cx++) {
            for (int cz = minCz; cz <= maxCz; cz++) {
                if (!session.isChunkCached(cx, cz)) {
                    return false;
                }
            }
        }
        return true;
    }

    public static void adjustSpawnYAboveCachedSurface(BridgeSession session) {
        if (session == null || Double.isNaN(session.y) || session.y < 0.0 || session.y >= 126.0) {
            return;
        }
        double minX = session.x - 0.29;
        double maxX = session.x + 0.29;
        double minZ = session.z - 0.29;
        double maxZ = session.z + 0.29;

        int startBx = (int) Math.floor(minX);
        int endBx = (int) Math.floor(maxX);
        int startBz = (int) Math.floor(minZ);
        int endBz = (int) Math.floor(maxZ);
        int by = (int) Math.floor(session.y);

        double targetY = session.y;
        for (int bx = startBx; bx <= endBx; bx++) {
            for (int bz = startBz; bz <= endBz; bz++) {
                int cx = Math.floorDiv(bx, 16);
                int cz = Math.floorDiv(bz, 16);
                if (!session.isChunkCached(cx, cz)) {
                    continue;
                }
                double hAtBy = cachedJavaBlockCollisionHeight(session, bx, by, bz);
                if (hAtBy > 0.0) {
                    double top = by + hAtBy;
                    if (top > targetY && (top - session.y) <= 1.55
                            && hasClearHeadroomAbove(session, startBx, endBx, startBz, endBz, top)) {
                        targetY = Math.max(targetY, top);
                    }
                }
                if (by > 0) {
                    double hBelow = cachedJavaBlockCollisionHeight(session, bx, by - 1, bz);
                    if (hBelow > 1.0) {
                        double topBelow = (by - 1) + hBelow;
                        if (topBelow > targetY && (topBelow - session.y) <= 1.0
                                && hasClearHeadroomAbove(session, startBx, endBx, startBz, endBz, topBelow)) {
                            targetY = Math.max(targetY, topBelow);
                        }
                    }
                }
            }
        }
        session.y = targetY;
    }

    private static boolean hasClearHeadroomAbove(
            BridgeSession session,
            int startBx,
            int endBx,
            int startBz,
            int endBz,
            double targetFeetY
    ) {
        double bodyMinY = targetFeetY + 1e-4;
        double bodyMaxY = targetFeetY + 1.79;
        int minHy = Math.max(0, (int) Math.floor(bodyMinY) - 1);
        int maxHy = Math.min(127, (int) Math.floor(bodyMaxY));
        for (int hx = startBx; hx <= endBx; hx++) {
            for (int hz = startBz; hz <= endBz; hz++) {
                for (int hy = minHy; hy <= maxHy; hy++) {
                    double h = cachedJavaBlockCollisionHeight(session, hx, hy, hz);
                    if (h > 0.0 && (hy + h) > bodyMinY && hy < bodyMaxY) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static double cachedJavaBlockCollisionHeight(BridgeSession session, int x, int y, int z) {
        if (y < 0 || y >= 128) {
            return 0.0;
        }
        int peId = session.getCachedPeBlockId(x, y, z);
        if (peId == 0) {
            return 0.0;
        }
        int peMeta = session.getCachedPeBlockMeta(x, y, z);
        BlockPaletteTranslator.MappedState mapped = session.blockTranslator.peBlockToJava(peId, peMeta);
        return javaBlockCollisionHeight(mapped.id(), mapped.meta());
    }

    private static double javaBlockCollisionHeight(int javaId, int meta) {
        return switch (javaId) {
            case 0, 6, 8, 9, 10, 11, 27, 28, 30, 31, 32, 37, 38, 39, 40,
                 50, 51, 55, 59, 63, 64, 65, 66, 68, 69, 70, 71, 72, 75, 76,
                 77, 83, 90, 104, 105, 106, 107, 115, 119, 127, 131, 132,
                 140, 141, 142, 143, 147, 148, 157, 175, 176, 177,
                 183, 184, 185, 186, 187, 193, 194, 195, 196, 197 -> 0.0;
            case 78 -> {
                int layers = meta & 0x07;
                yield layers == 0 ? 0.0 : layers * 0.125;
            }
            case 171 -> 0.0625;
            case 111 -> 0.015625;
            case 93, 94, 149, 150 -> 0.125;
            case 151, 178 -> 0.375;
            case 44, 126, 182 -> (meta & 0x08) != 0 ? 1.0 : 0.5;
            case 53, 67, 108, 109, 114, 128, 134, 135, 136, 156, 163, 164, 180 ->
                    (meta & 0x04) != 0 ? 1.0 : 0.5;
            case 92, 144 -> 0.5;
            case 26 -> 0.5625;
            case 116 -> 0.75;
            case 120 -> (meta & 0x04) != 0 ? 1.0 : 0.8125;
            case 54, 88, 117, 130, 146 -> 0.875;
            case 60 -> 0.9375;
            case 96, 167 -> {
                if ((meta & 0x04) != 0) {
                    yield 0.0;
                }
                yield (meta & 0x08) != 0 ? 1.0 : 0.1875;
            }
            case 85, 113, 139, 188, 189, 190, 191, 192 -> 1.5;
            default -> 1.0;
        };
    }

    private static void flushInitialPosLook(BridgeSession session) {
        if (!session.pendingInitialPosLook) {
            return;
        }
        session.pendingInitialPosLook = false;
        session.cancelPendingPosLook();
        adjustSpawnYAboveCachedSurface(session);
        sendJavaPlayerPosLook(session, session.x, session.y, session.z, session.yaw, session.pitch);
    }

    private static void sendJavaPlayerPosLook(
            BridgeSession session, double x, double y, double z, float yaw, float pitch
    ) {
        ByteBuf posLook = session.javaChannel.alloc().buffer(35);
        JavaVarIntCodec.writeVarInt(posLook, JavaPacketIds.PLAY_CB_PLAYER_POS_LOOK);
        posLook.writeDouble(x);
        posLook.writeDouble(y);
        posLook.writeDouble(z);
        posLook.writeFloat(yaw);
        posLook.writeFloat(pitch);
        posLook.writeByte(0);
        session.sendToJava(posLook);
    }

    private static void sendJavaRespawnSequence(BridgeSession session) {
        session.cancelPendingRespawnFallback();
        session.awaitingRespawn = false;
        session.clientRequestedRespawn = false;
        if (session.health <= 0f) {
            session.health = 20.0f;
        }

        int radius = Math.max(2, session.config.viewDistance());
        List<byte[]> chunksToResend = new ArrayList<>();
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                byte[] pktBytes = session.cachedJavaChunkPackets.get(
                        BridgeSession.chunkKey(session.spawnChunkX + dx, session.spawnChunkZ + dz));
                if (pktBytes != null && pktBytes.length > 0) {
                    chunksToResend.add(pktBytes);
                }
            }
        }

        session.resetWorldState(false);

        int tempDim = (session.dimension == 0) ? 1 : 0;
        sendJavaRespawnPacket(session, tempDim, session.gamemode);
        sendJavaRespawnPacket(session, session.dimension, session.gamemode);

        for (byte[] rawChunk : chunksToResend) {
            ByteBuf chunkPkt = session.javaChannel.alloc().buffer(rawChunk.length);
            chunkPkt.writeBytes(rawChunk);
            session.sendToJava(chunkPkt);
        }

        ByteBuf spawnPos = session.javaChannel.alloc().buffer(10);
        JavaVarIntCodec.writeVarInt(spawnPos, JavaPacketIds.PLAY_CB_SPAWN_POSITION);
        spawnPos.writeLong(JavaVarIntCodec.encodePosition(
                (int) Math.floor(session.x), (int) Math.floor(session.y), (int) Math.floor(session.z)));
        session.sendToJava(spawnPos);

        sendJavaPlayerAbilities(session);
        sendJavaHeldItemChange(session);
        sendJavaUpdateHealth(session);
        sendJavaPlayerPosLook(session, session.x, session.y, session.z, session.yaw, session.pitch);
        sendJavaWindowItems(session, 0);
        reemitActiveSelfEffects(session);
    }

    private static void sendJavaSpawnPlayer(
            BridgeSession session, int javaEid, BridgeSession.SpawnedPlayerState state, boolean invisible
    ) {
        ByteBuf spawn = session.javaChannel.alloc().buffer(54);
        JavaVarIntCodec.writeVarInt(spawn, JavaPacketIds.PLAY_CB_SPAWN_PLAYER);
        JavaVarIntCodec.writeVarInt(spawn, javaEid);
        spawn.writeLong(state.uuid().getMostSignificantBits());
        spawn.writeLong(state.uuid().getLeastSignificantBits());
        spawn.writeInt((int) Math.floor(state.x() * 32.0));
        spawn.writeInt((int) Math.floor(state.y() * 32.0));
        spawn.writeInt((int) Math.floor(state.z() * 32.0));
        spawn.writeByte((byte) (state.yaw() * 256.0f / 360.0f));
        spawn.writeByte((byte) (state.pitch() * 256.0f / 360.0f));
        int heldId = state.heldJavaItemId();
        spawn.writeShort(BlockPaletteTranslator.isValidJava188ItemId(heldId) ? heldId : 0);
        if (invisible) {
            spawn.writeByte(0);
            spawn.writeByte(0x20);
        }
        // EntityPlayer metadata: index 10 (Skin parts byte = 0x7F), followed by 0x7F terminator
        spawn.writeByte(10);
        spawn.writeByte(0x7F);
        spawn.writeByte(0x7F);
        session.sendToJava(spawn);
    }

    private static void sendJavaOpenWindow(
            BridgeSession session, int windowId, InventoryWindow.WindowType winType, int slots
    ) {
        ByteBuf open = session.javaChannel.alloc().buffer(48);
        JavaVarIntCodec.writeVarInt(open, JavaPacketIds.PLAY_CB_OPEN_WINDOW);
        open.writeByte(windowId);
        String javaType = switch (winType) {
            case CRAFTING_TABLE -> "minecraft:crafting_table";
            case FURNACE -> "minecraft:furnace";
            case ENCHANTING_TABLE -> "minecraft:enchanting_table";
            case BREWING_STAND -> "minecraft:brewing_stand";
            case ANVIL -> "minecraft:anvil";
            case DISPENSER -> "minecraft:dispenser";
            case HOPPER -> "minecraft:hopper";
            default -> "minecraft:chest";
        };
        JavaVarIntCodec.writeString(open, javaType);
        JsonObject titleJson = new JsonObject();
        String titleText = switch (winType) {
            case CRAFTING_TABLE -> "Crafting";
            case FURNACE -> "Furnace";
            case ENCHANTING_TABLE -> "Enchant";
            case BREWING_STAND -> "Brewing Stand";
            case ANVIL -> "Repair & Name";
            case DISPENSER -> "Dispenser";
            case HOPPER -> "Item Hopper";
            case CHEST_54 -> "Large Chest";
            default -> "Chest";
        };
        titleJson.addProperty("text", titleText);
        JavaVarIntCodec.writeString(open, titleJson.toString());
        int javaSlotCount = switch (winType) {
            case CRAFTING_TABLE, ENCHANTING_TABLE, ANVIL -> 0;
            case FURNACE -> 3;
            case BREWING_STAND -> 4;
            case HOPPER -> 5;
            case DISPENSER -> 9;
            case CHEST_54 -> 54;
            case CHEST_27 -> (slots > 0 && slots <= 54) ? slots : 27;
            default -> slots;
        };
        open.writeByte(javaSlotCount);
        session.sendToJava(open);
    }

    private static boolean isCraftingTableBlock(BridgeSession session, int x, int y, int z) {
        int id = session.getCachedPeBlockId(x, y, z);
        return id == 58 || id == 245;
    }

    private static int[] offsetByFace(int x, int y, int z, int face) {
        return switch (face) {
            case 0 -> new int[]{x, y - 1, z};
            case 1 -> new int[]{x, y + 1, z};
            case 2 -> new int[]{x, y, z - 1};
            case 3 -> new int[]{x, y, z + 1};
            case 4 -> new int[]{x - 1, y, z};
            case 5 -> new int[]{x + 1, y, z};
            default -> new int[]{x, y, z};
        };
    }

    private static void sendPeMobEquipment(BridgeSession session, int hotbarSlot) {
        PeProtocolVersion ver = session.peVersion;
        int clampedSlot = Math.max(0, Math.min(8, hotbarSlot));
        ItemStack held = session.inventoryWindow.getHeldItem().toPeCompatible(session.blockTranslator, ver);
        ByteBuf equip = session.javaChannel.alloc().buffer(24);
        equip.writeByte(PePacketIds.wireId(ver, LogicalPacket.MOB_EQUIPMENT));
        equip.writeLong(session.entityId);
        ItemStack.writePeSlot(equip, held);
        // PocketMine 0.14.3 PlayerInventory::setHeldItemIndex subtracts getHotbarSize() (9) from $slot
        equip.writeByte(clampedSlot + 9);
        equip.writeByte(clampedSlot);
        session.sendToPe(equip, true);
    }

    private static void sendPeCraftingEvent(
            BridgeSession session,
            int windowId,
            RecipeRegistry.Recipe recipe,
            List<ItemStack> peMatrixInputs
    ) {
        PeProtocolVersion ver = session.peVersion;
        ByteBuf evt = session.javaChannel.alloc().buffer(128);
        evt.writeByte(PePacketIds.wireId(ver, LogicalPacket.CRAFTING_EVENT));
        evt.writeByte(windowId == 0 ? 0 : 1);
        evt.writeInt((recipe.isBig() || session.inventoryWindow.getActiveWindowType().craftGridSize == 3) ? 1 : 0);
        evt.writeLong(recipe.id().getMostSignificantBits());
        evt.writeLong(recipe.id().getLeastSignificantBits());

        List<ItemStack> inputsToSend;
        if (recipe instanceof RecipeRegistry.ShapelessRecipe) {
            inputsToSend = new ArrayList<>();
            for (ItemStack s : peMatrixInputs) {
                if (s != null && !s.isEmpty()) {
                    inputsToSend.add(s);
                }
            }
        } else {
            inputsToSend = peMatrixInputs;
        }

        evt.writeInt(inputsToSend.size());
        for (ItemStack inItem : inputsToSend) {
            ItemStack.writePeSlot(evt, inItem.toPeCompatible(session.blockTranslator, ver));
        }
        evt.writeInt(1);
        ItemStack peOut = recipe.peResult() != null && !recipe.peResult().isEmpty()
                ? recipe.peResult()
                : recipe.result().toPeCompatible(session.blockTranslator, ver);
        ItemStack.writePeSlot(evt, peOut);
        session.sendToPe(evt, true);
    }

    private static void flushPendingPeInventoryDiffs(BridgeSession session) {
        List<InventoryWindow.PeSlotSync> ops = session.inventoryWindow.flushPeDiffOps();
        if (ops.isEmpty()) {
            return;
        }
        PeProtocolVersion ver = session.peVersion;
        int heldHotbar = session.inventoryWindow.getHeldHotbarSlot();
        for (InventoryWindow.PeSlotSync op : ops) {
            ByteBuf pkt = session.javaChannel.alloc().buffer(24);
            pkt.writeByte(PePacketIds.wireId(ver, LogicalPacket.CONTAINER_SET_SLOT));
            pkt.writeByte(op.peWindowId());
            pkt.writeShort(op.peSlot());
            pkt.writeShort(heldHotbar);
            ItemStack.writePeSlot(pkt, op.javaItem().toPeCompatible(session.blockTranslator, ver));
            session.sendToPe(pkt, true);
        }
    }

    private static void sendJavaSetSlot(BridgeSession session, int windowId, int javaSlot, ItemStack stack) {
        ByteBuf setSlot = session.javaChannel.alloc().buffer(16);
        JavaVarIntCodec.writeVarInt(setSlot, JavaPacketIds.PLAY_CB_SET_SLOT);
        setSlot.writeByte(windowId);
        setSlot.writeShort(javaSlot);
        ItemStack.writeJavaSlot(setSlot, stack);
        session.sendToJava(setSlot);
    }

    private static void sendJavaWindowItems(BridgeSession session, int windowId) {
        ItemStack[] slots = session.inventoryWindow.getWindowSlots(windowId);
        ByteBuf pkt = session.javaChannel.alloc().buffer(16 + slots.length * 8);
        JavaVarIntCodec.writeVarInt(pkt, JavaPacketIds.PLAY_CB_WINDOW_ITEMS);
        pkt.writeByte(windowId);
        pkt.writeShort(slots.length);
        for (ItemStack s : slots) {
            ItemStack.writeJavaSlot(pkt, s);
        }
        session.sendToJava(pkt);
    }

    private static void sendJavaCursorSlot(BridgeSession session) {
        sendJavaSetSlot(session, -1, -1, session.inventoryWindow.getCursorItem());
    }

    private static void sendPeMovePlayer(BridgeSession session) {
        PeProtocolVersion ver = session.peVersion;
        ByteBuf move = session.javaChannel.alloc().buffer(36);
        move.writeByte(PePacketIds.wireId(ver, LogicalPacket.MOVE_PLAYER));
        move.writeLong(session.entityId);
        move.writeFloat((float) session.x);
        move.writeFloat((float) (session.y + PE_EYE_OFFSET));
        move.writeFloat((float) session.z);
        move.writeFloat(session.yaw);
        move.writeFloat(session.yaw);
        move.writeFloat(session.pitch);
        move.writeByte(0);
        move.writeByte(session.onGround ? 1 : 0);
        session.sendToPe(move, false);
    }

    private static void sendJavaEntityTeleport(
            BridgeSession session, int eid, double x, double y, double z, float yaw, float pitch
    ) {
        ByteBuf pkt = session.javaChannel.alloc().buffer(26);
        JavaVarIntCodec.writeVarInt(pkt, JavaPacketIds.PLAY_CB_ENTITY_TELEPORT);
        JavaVarIntCodec.writeVarInt(pkt, eid);
        pkt.writeInt((int) Math.floor(x * 32.0));
        pkt.writeInt((int) Math.floor(y * 32.0));
        pkt.writeInt((int) Math.floor(z * 32.0));
        pkt.writeByte((byte) (yaw * 256.0f / 360.0f));
        pkt.writeByte((byte) (pitch * 256.0f / 360.0f));
        pkt.writeBoolean(true);
        session.sendToJava(pkt);
    }

    private static void sendJavaEntityHeadLook(BridgeSession session, int eid, float headYaw) {
        ByteBuf pkt = session.javaChannel.alloc().buffer(8);
        JavaVarIntCodec.writeVarInt(pkt, JavaPacketIds.PLAY_CB_ENTITY_HEAD_LOOK);
        JavaVarIntCodec.writeVarInt(pkt, eid);
        pkt.writeByte((byte) (headYaw * 256.0f / 360.0f));
        session.sendToJava(pkt);
    }

    private static int resolveEffectiveGamemode(BridgeSession session) {
        if ((session.adventureFlags & 0x100) != 0) {
            return 3; // Spectator
        }
        if ((session.baseGamemode & 0x01) != 0) {
            return 1; // Creative
        }
        if ((session.adventureFlags & 0x01) != 0) {
            return 2; // Adventure
        }
        return 0; // Survival
    }

    private static void applyJavaGamemodeUpdate(BridgeSession session, int newGamemode) {
        int clamped = Math.max(0, Math.min(3, newGamemode));
        session.gamemode = clamped;

        ByteBuf statePkt = session.javaChannel.alloc().buffer(8);
        JavaVarIntCodec.writeVarInt(statePkt, JavaPacketIds.PLAY_CB_CHANGE_GAME_STATE);
        statePkt.writeByte(3);
        statePkt.writeFloat((float) clamped);
        session.sendToJava(statePkt);

        sendJavaPlayerAbilities(session);

        ByteBuf tabGm = session.javaChannel.alloc().buffer(24);
        JavaVarIntCodec.writeVarInt(tabGm, JavaPacketIds.PLAY_CB_PLAYER_LIST_ITEM);
        JavaVarIntCodec.writeVarInt(tabGm, 1); // UPDATE_GAMEMODE
        JavaVarIntCodec.writeVarInt(tabGm, 1);
        tabGm.writeLong(session.uuid.getMostSignificantBits());
        tabGm.writeLong(session.uuid.getLeastSignificantBits());
        JavaVarIntCodec.writeVarInt(tabGm, clamped);
        session.sendToJava(tabGm);
    }

    private static void sendJavaPlayerAbilities(BridgeSession session) {
        byte flags = 0;
        if (session.gamemode == 1) {
            flags = 0x0D;
        } else if (session.gamemode == 3) {
            flags = 0x07;
        } else if (session.allowFlight) {
            flags = 0x04;
        }
        ByteBuf abilities = session.javaChannel.alloc().buffer(12);
        JavaVarIntCodec.writeVarInt(abilities, JavaPacketIds.PLAY_CB_PLAYER_ABILITIES);
        abilities.writeByte(flags);
        abilities.writeFloat(0.05f);
        abilities.writeFloat(0.1f);
        session.sendToJava(abilities);
    }

    private static void sendJavaUpdateHealth(BridgeSession session) {
        ByteBuf pkt = session.javaChannel.alloc().buffer(14);
        JavaVarIntCodec.writeVarInt(pkt, JavaPacketIds.PLAY_CB_UPDATE_HEALTH);
        pkt.writeFloat(Math.max(0f, Math.min(20f, session.health)));
        JavaVarIntCodec.writeVarInt(pkt, Math.max(0, Math.min(20, Math.round(session.food))));
        pkt.writeFloat(Math.max(0f, Math.min(20f, session.saturation)));
        session.sendToJava(pkt);
    }

    private static void resolveSelfPluginSkinUpdate(
            BridgeSession session, String rawName, String skinId, byte[] skinData
    ) {
        SkinService.resolvePePlayerSkinAsync(rawName, skinId, skinData, session.computeExecutor)
                .thenAccept(resolved -> {
                    if (!resolved.hasMojangTextures() || !session.javaChannel.isActive()) {
                        return;
                    }
                    session.javaChannel.eventLoop().execute(() -> {
                        session.applySkinProfile(resolved);
                        refreshSelfTabSkin(session);
                    });
                });
    }

    private static void registerPlayerListAndResolveSkin(
            BridgeSession session,
            UUID javaUuid,
            String name,
            String skinId,
            byte[] skinData
    ) {
        String profileName = sanitizeJavaProfileName(name, javaUuid);
        session.pendingPlayerListRemovals.remove(javaUuid);
        session.playerListProfiles.put(javaUuid, profileName);
        if (name != null) {
            session.playerDisplayNames.put(javaUuid, name);
        }
        if (skinId != null && !skinId.isEmpty()) {
            session.playerPeSkinIds.put(javaUuid, skinId);
        }
        if (skinData != null && skinData.length > 0) {
            session.playerPeSkinData.put(javaUuid, skinData);
        }
        sendRemotePlayerTabAndResolveSkin(session, javaUuid, profileName, name, skinId, skinData, 0);
    }

    private static void sendRemotePlayerTabAndResolveSkin(
            BridgeSession session,
            UUID javaUuid,
            String profileName,
            String rawDisplayName,
            String peSkinId,
            byte[] peSkinData,
            int gamemode
    ) {
        SkinService.SkinProfile cached = session.resolvedPlayerSkins.get(javaUuid);
        if (cached == null || !cached.hasMojangTextures()) {
            cached = SkinService.getCachedBySkinData(peSkinData);
        }
        if (cached == null || !cached.hasMojangTextures()) {
            cached = SkinService.getCached(rawDisplayName);
        }
        if (cached != null && cached.hasMojangTextures()) {
            session.resolvedPlayerSkins.put(javaUuid, cached);
            if (!session.activePlayerListUuids.contains(javaUuid)) {
                sendJavaPlayerListAdd(
                        session, javaUuid, profileName, rawDisplayName, gamemode,
                        cached.mojangTextureValue(), cached.mojangTextureSignature()
                );
            } else if (!Objects.equals(session.lastSentPlayerTextureValue.get(javaUuid), cached.mojangTextureValue())) {
                enqueueSkinRefresh(session, javaUuid);
            }
            return;
        }

        // Emit immediate entry if not yet present in Java Tab List so SpawnPlayer never arrives before PlayerListItem
        if (!session.activePlayerListUuids.contains(javaUuid)) {
            sendJavaPlayerListAdd(session, javaUuid, profileName, rawDisplayName, gamemode, null, null);
        }

        boolean hasRenderableSkin = SkinService.isRenderableMcpeSkin(peSkinData);
        if (!session.skinLookupInFlight.add(javaUuid) && !hasRenderableSkin) {
            return;
        }

        // Asynchronously resolve Mojang / custom MineSkin signed textures on dedicated skin pool
        SkinService.resolvePePlayerSkinAsync(rawDisplayName, peSkinId, peSkinData, session.computeExecutor)
                .whenComplete((resolved, err) -> {
                    session.skinLookupInFlight.remove(javaUuid);
                    if (err != null || resolved == null || !resolved.hasMojangTextures() || !session.javaChannel.isActive()) {
                        return;
                    }
                    session.resolvedPlayerSkins.put(javaUuid, resolved);
                    session.javaChannel.eventLoop().execute(() -> {
                        if (!session.javaChannel.isActive()) {
                            return;
                        }
                        if (!session.playerListProfiles.containsKey(javaUuid) && !session.javaUuidOwnerEntityId.containsKey(javaUuid)) {
                            return;
                        }
                        if (Objects.equals(session.lastSentPlayerTextureValue.get(javaUuid), resolved.mojangTextureValue())) {
                            return;
                        }
                        enqueueSkinRefresh(session, javaUuid);
                    });
                });
    }

    private static void applySkinRefreshToJava(BridgeSession session, UUID javaUuid) {
        if (!session.javaChannel.isActive()) {
            return;
        }
        Long ownerEid = session.javaUuidOwnerEntityId.get(javaUuid);
        if (ownerEid == null && !session.activePlayerListUuids.contains(javaUuid)) {
            return;
        }
        SkinService.SkinProfile resolved = session.resolvedPlayerSkins.get(javaUuid);
        if (resolved == null || !resolved.hasMojangTextures()) {
            return;
        }
        if (Objects.equals(session.lastSentPlayerTextureValue.get(javaUuid), resolved.mojangTextureValue())) {
            return;
        }
        String profileName = session.playerListProfiles.getOrDefault(javaUuid, sanitizeJavaProfileName(null, javaUuid));
        String displayName = session.playerDisplayNames.getOrDefault(javaUuid, profileName);

        session.bumpTabRemovalEpoch(javaUuid);
        sendJavaPlayerListRemove(session, javaUuid);
        sendJavaPlayerListAdd(
                session, javaUuid, profileName, displayName, 0,
                resolved.mojangTextureValue(), resolved.mojangTextureSignature()
        );

        BridgeSession.SpawnedPlayerState spawned = ownerEid != null ? session.spawnedRemotePlayers.get(ownerEid) : null;
        if (spawned != null) {
            int javaEid = session.resolveJavaEntityId(spawned.entityId());
            ByteBuf destroy = session.javaChannel.alloc().buffer(8);
            JavaVarIntCodec.writeVarInt(destroy, JavaPacketIds.PLAY_CB_DESTROY_ENTITIES);
            JavaVarIntCodec.writeVarInt(destroy, 1);
            JavaVarIntCodec.writeVarInt(destroy, javaEid);
            session.sendToJava(destroy);
            BridgeSession.TrackedEntityState tracked = session.trackedEntities.get(spawned.entityId());
            sendJavaSpawnPlayer(session, javaEid, spawned, tracked != null && tracked.invisible());
            sendJavaEntityHeadLook(session, javaEid, spawned.headYaw());
            if (spawned.heldItem() != null && !spawned.heldItem().isEmpty()) {
                sendJavaEntityEquipment(session, javaEid, 0, spawned.heldItem());
            }
            if (spawned.helmet() != null && !spawned.helmet().isEmpty()) {
                sendJavaEntityEquipment(session, javaEid, 4, spawned.helmet());
            }
            if (spawned.chestplate() != null && !spawned.chestplate().isEmpty()) {
                sendJavaEntityEquipment(session, javaEid, 3, spawned.chestplate());
            }
            if (spawned.leggings() != null && !spawned.leggings().isEmpty()) {
                sendJavaEntityEquipment(session, javaEid, 2, spawned.leggings());
            }
            if (spawned.boots() != null && !spawned.boots().isEmpty()) {
                sendJavaEntityEquipment(session, javaEid, 1, spawned.boots());
            }
        }
        if (!session.realPlayerJavaUuids.contains(javaUuid)) {
            scheduleNpcTabRemoval(session, javaUuid, 600);
        }
    }

    private static void sendJavaPlayerListAdd(
            BridgeSession session,
            UUID uuid,
            String profileName,
            String rawDisplayName,
            int gamemode,
            String textureValue,
            String textureSignature
    ) {
        String safeName = sanitizeJavaProfileName(profileName, uuid);
        session.activePlayerListUuids.add(uuid);
        ByteBuf listPkt = session.javaChannel.alloc().buffer(128);
        JavaVarIntCodec.writeVarInt(listPkt, JavaPacketIds.PLAY_CB_PLAYER_LIST_ITEM);
        JavaVarIntCodec.writeVarInt(listPkt, 0); // ADD_PLAYER
        JavaVarIntCodec.writeVarInt(listPkt, 1);
        listPkt.writeLong(uuid.getMostSignificantBits());
        listPkt.writeLong(uuid.getLeastSignificantBits());
        JavaVarIntCodec.writeString(listPkt, safeName);

        boolean hasTextures = SkinService.isValidTexturePayload(textureValue, textureSignature);
        if (hasTextures) {
            session.lastSentPlayerTextureValue.put(uuid, textureValue);
            JavaVarIntCodec.writeVarInt(listPkt, 1);
            JavaVarIntCodec.writeString(listPkt, "textures");
            JavaVarIntCodec.writeString(listPkt, textureValue);
            listPkt.writeBoolean(true);
            JavaVarIntCodec.writeString(listPkt, textureSignature);
        } else {
            session.lastSentPlayerTextureValue.remove(uuid);
            JavaVarIntCodec.writeVarInt(listPkt, 0);
        }

        JavaVarIntCodec.writeVarInt(listPkt, gamemode);
        JavaVarIntCodec.writeVarInt(listPkt, 20);
        if (rawDisplayName != null && !rawDisplayName.isEmpty() && !rawDisplayName.equals(safeName)) {
            listPkt.writeBoolean(true);
            JsonObject displayJson = new JsonObject();
            displayJson.addProperty("text", clampChars(rawDisplayName, 256));
            JavaVarIntCodec.writeString(listPkt, displayJson.toString());
        } else {
            listPkt.writeBoolean(false);
        }
        session.sendToJava(listPkt);
    }

    private static void sendJavaPlayerListRemove(BridgeSession session, UUID uuid) {
        session.activePlayerListUuids.remove(uuid);
        session.lastSentPlayerTextureValue.remove(uuid);
        ByteBuf listPkt = session.javaChannel.alloc().buffer(24);
        JavaVarIntCodec.writeVarInt(listPkt, JavaPacketIds.PLAY_CB_PLAYER_LIST_ITEM);
        JavaVarIntCodec.writeVarInt(listPkt, 4); // REMOVE_PLAYER
        JavaVarIntCodec.writeVarInt(listPkt, 1);
        listPkt.writeLong(uuid.getMostSignificantBits());
        listPkt.writeLong(uuid.getLeastSignificantBits());
        session.sendToJava(listPkt);
    }

    private static void scheduleEatCompletion(BridgeSession session, int expectedItemId) {
        session.cancelPendingEat();
        final int eatHotbarSlot = session.inventoryWindow.getHeldHotbarSlot();
        session.pendingEatTask = session.javaChannel.eventLoop().schedule(() -> {
            session.pendingEatTask = null;
            if (!session.javaChannel.isActive()) {
                return;
            }
            if (session.inventoryWindow.getHeldHotbarSlot() != eatHotbarSlot) {
                return;
            }
            ItemStack currentHeld = session.inventoryWindow.getHeldItem();
            if (expectedItemId > 0 && !currentHeld.isEmpty()
                    && currentHeld.id() != expectedItemId
                    && currentHeld.toPeCompatible(session.blockTranslator, session.peVersion).id() != expectedItemId) {
                return;
            }

            ByteBuf finish = session.javaChannel.alloc().buffer(10);
            finish.writeByte(PePacketIds.wireId(session.peVersion, LogicalPacket.ENTITY_EVENT));
            finish.writeLong(session.entityId);
            finish.writeByte(9); // EntityEventPacket::USE_ITEM
            session.sendToPe(finish, true);

            ByteBuf status = session.javaChannel.alloc().buffer(6);
            JavaVarIntCodec.writeVarInt(status, JavaPacketIds.PLAY_CB_ENTITY_STATUS);
            status.writeInt((int) session.entityId);
            status.writeByte(9);
            session.sendToJava(status);
        }, 1650, TimeUnit.MILLISECONDS);
    }

    public static boolean isConsumableFoodOrDrink(int itemId) {
        return switch (itemId) {
            case 260, 282, 297, 319, 320, 322, 335, 349, 350, 357, 360,
                 363, 364, 365, 366, 367, 373, 375, 391, 392, 393, 394, 396,
                 400, 411, 412, 413, 423, 424, 457, 459 -> true;
            default -> false;
        };
    }

    private static void sendJavaDisconnect(BridgeSession session, String reason) {
        ByteBuf pkt = session.javaChannel.alloc().buffer(64);
        JavaVarIntCodec.writeVarInt(pkt, JavaPacketIds.PLAY_CB_DISCONNECT);
        JsonObject json = new JsonObject();
        json.addProperty("text", clampChars(reason, 4096));
        JavaVarIntCodec.writeString(pkt, json.toString());
        session.sendToJava(pkt);
        session.closeAll(reason);
    }

    public static String sanitizeJavaProfileName(String raw, UUID uuid) {
        if (raw == null || raw.isEmpty()) {
            return fallbackProfileName(uuid);
        }
        String extracted = SkinService.extractMojangLookupName(raw);
        if (extracted != null && !extracted.isEmpty()) {
            return extracted.length() > 16 ? extracted.substring(0, 16) : extracted;
        }
        String stripped = MC_COLOR_PATTERN.matcher(raw).replaceAll("");
        StringBuilder clean = new StringBuilder(16);
        for (int i = 0; i < stripped.length() && clean.length() < 16; i++) {
            char c = stripped.charAt(i);
            if (c < 0x20 || c == 0x7F || c == '\n' || c == '\r') {
                continue;
            }
            if (clean.length() == 0 && Character.isWhitespace(c)) {
                continue;
            }
            if (clean.length() == 15 && Character.isHighSurrogate(c)) {
                break;
            }
            clean.append(c);
        }
        String trimmed = clean.toString().trim();
        if (trimmed.isEmpty()) {
            return fallbackProfileName(uuid);
        }
        return trimmed.length() > 16 ? trimmed.substring(0, 16) : trimmed;
    }

    private static String fallbackProfileName(UUID uuid) {
        String hex = Long.toHexString(uuid != null ? uuid.getMostSignificantBits() : 0L);
        String name = "PE_" + hex;
        return name.length() > 16 ? name.substring(0, 16) : name;
    }

    private static short clampVelocity(float v) {
        double scaled = Math.max(-32767.0, Math.min(32767.0, v * 8000.0));
        return (short) Math.round(scaled);
    }

    private static String clampChars(String s, int maxChars) {
        if (s == null) {
            return "";
        }
        return s.length() <= maxChars ? s : s.substring(0, maxChars);
    }

    private static String readPeString(ByteBuf in) {
        byte[] bytes = readPeBytes(in);
        return bytes.length == 0 ? "" : new String(bytes, StandardCharsets.UTF_8);
    }

    private static byte[] readPeBytes(ByteBuf in) {
        if (in.readableBytes() < 2) {
            return new byte[0];
        }
        int len = in.readUnsignedShort();
        if (len <= 0 || in.readableBytes() < len) {
            return new byte[0];
        }
        byte[] bytes = new byte[len];
        in.readBytes(bytes);
        return bytes;
    }

    private static void writePeString(ByteBuf out, String s) {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        out.writeShort(bytes.length);
        out.writeBytes(bytes);
    }

    private static UUID readUuid(ByteBuf in) {
        long msb = in.readLong();
        long lsb = in.readLong();
        return new UUID(msb, lsb);
    }

    private static ItemStack translatePeSlotToJava(BridgeSession session, ItemStack peSlot) {
        if (peSlot == null || peSlot.isEmpty()) {
            return ItemStack.EMPTY;
        }
        ItemStack javaItem = peSlot.toJavaCompatible(session.blockTranslator);
        if (peSlot.id() == 358) {
            long peMapId = PeNbtReader.extractMapUuid(peSlot.nbtData(), peSlot.damage());
            short javaMapId = session.resolveJavaMapId(peMapId);
            enqueueMapInfoRequest(session, peMapId);
            return new ItemStack(358, javaItem.count(), javaMapId & 0x7FFF, javaItem.nbtData());
        }
        return javaItem;
    }

    private static boolean looksLikeMapTextureHeader(ByteBuf in) {
        if (in.readableBytes() < 16) {
            return false;
        }
        int idx = in.readerIndex();
        int w = in.getInt(idx);
        int h = in.getInt(idx + 4);
        int xo = in.getInt(idx + 8);
        int yo = in.getInt(idx + 12);
        return w > 0 && w <= 128 && h > 0 && h <= 128
                && xo >= 0 && yo >= 0 && xo + w <= 128 && yo + h <= 128
                && in.readableBytes() == 16 + (w * h * 4);
    }

    private static byte[] cropPeMapPixels(byte[] src, int srcW, int dstW, int dstH) {
        byte[] cropped = new byte[dstW * dstH * 4];
        for (int row = 0; row < dstH; row++) {
            System.arraycopy(src, row * srcW * 4, cropped, row * dstW * 4, dstW * 4);
        }
        return cropped;
    }

    private static String computeMapContentDigest(
            byte scale, int xOffset, int yOffset, int width, int height, byte[] javaColors
    ) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(scale);
            md.update((byte) xOffset);
            md.update((byte) yOffset);
            md.update((byte) width);
            md.update((byte) height);
            md.update(javaColors);
            return HexFormat.of().formatHex(md.digest());
        } catch (Exception e) {
            return scale + ":" + xOffset + ":" + yOffset + ":" + width + ":" + height + ":" + Arrays.hashCode(javaColors);
        }
    }

    private static void handleTranslatedMapPayload(
            BridgeSession session,
            long peMapId,
            byte scale,
            int width,
            int height,
            int xOffset,
            int yOffset,
            byte[] javaColors
    ) {
        String digest = computeMapContentDigest(scale, xOffset, yOffset, width, height, javaColors);
        boolean isFullTile = (width == 128 && height == 128 && xOffset == 0 && yOffset == 0);
        short targetJavaMapId = session.resolveJavaMapId(peMapId);

        if (isFullTile) {
            String prevPeDigest = session.peMapLastFullDigest.put(peMapId, digest);
            Short canonical = session.fullTileDigestToCanonicalJavaId.get(digest);
            if (canonical != null && canonical != targetJavaMapId) {
                // Rebind identical full map tiles onto one canonical Java map ID to save client GL textures
                session.peToJavaMapIds.put(peMapId, canonical);
                remapSpawnedFramesToJavaMapId(session, peMapId, canonical);
                if (Objects.equals(session.lastSentMapDigestByJavaId.get(canonical), digest)) {
                    return;
                }
                enqueueMapPayload(session, new BridgeSession.QueuedMapPayload(
                        canonical, scale, width, height, xOffset, yOffset, javaColors, digest
                ));
                return;
            }
            // If this peMapId previously shared another tile's canonical ID and dynamically changed pixels, detach it cleanly
            if (prevPeDigest != null && !prevPeDigest.equals(digest) && isJavaMapIdShared(session, targetJavaMapId, peMapId)) {
                targetJavaMapId = session.allocateDedicatedJavaMapId(peMapId);
                remapSpawnedFramesToJavaMapId(session, peMapId, targetJavaMapId);
            }
            session.fullTileDigestToCanonicalJavaId.putIfAbsent(digest, targetJavaMapId);
        }

        if (Objects.equals(session.lastSentMapDigestByJavaId.get(targetJavaMapId), digest)) {
            return;
        }
        enqueueMapPayload(session, new BridgeSession.QueuedMapPayload(
                targetJavaMapId, scale, width, height, xOffset, yOffset, javaColors, digest
        ));
    }

    private static boolean isJavaMapIdShared(BridgeSession session, short javaMapId, long excludePeMapId) {
        for (Map.Entry<Long, Short> e : session.peToJavaMapIds.entrySet()) {
            if (e.getKey() != excludePeMapId && e.getValue() == javaMapId) {
                return true;
            }
        }
        return false;
    }

    private static void remapSpawnedFramesToJavaMapId(BridgeSession session, long peMapId, short newJavaMapId) {
        for (Map.Entry<Long, Long> entry : session.itemFramePeMapIds.entrySet()) {
            if (entry.getValue() != peMapId) {
                continue;
            }
            long posKey = entry.getKey();
            BridgeSession.QueuedItemFrameUpdate prevMeta = session.spawnedItemFrameMetadata.get(posKey);
            boolean keepSpawnNeeded = false;
            if (prevMeta == null) {
                prevMeta = session.pendingItemFrameUpdates.get(posKey);
                if (prevMeta == null) {
                    continue;
                }
                keepSpawnNeeded = prevMeta.spawnNeeded();
            }
            ItemStack nextItem = ItemStack.of(358, Math.max(1, prevMeta.frameItem().count()), newJavaMapId & 0x7FFF);
            BridgeSession.QueuedItemFrameUpdate updated = new BridgeSession.QueuedItemFrameUpdate(
                    posKey, prevMeta.frameEid(), prevMeta.bx(), prevMeta.by(), prevMeta.bz(),
                    prevMeta.javaFacing(), keepSpawnNeeded, nextItem, prevMeta.rotation(), peMapId
            );
            enqueueItemFrameUpdate(session, updated);
        }
    }

    private static final int MAX_MAPS_PER_WINDOW = 6;
    private static final int MAX_MAP_REQS_PER_WINDOW = 8;
    private static final int MAX_FRAMES_PER_WINDOW = 12;
    private static final int MAX_SKIN_REFRESHES_PER_WINDOW = 4;

    private static void enqueueMapInfoRequest(BridgeSession session, long peMapId) {
        if (!session.requestedPeMapIds.add(peMapId)) {
            return;
        }
        if (session.pendingMapRequestSet.add(peMapId)) {
            session.pendingMapRequestOrder.addLast(peMapId);
        }
        flushPacedDeliveries(session, false);
        ensureDeliveryFlushScheduled(session);
    }

    private static void enqueueMapPayload(BridgeSession session, BridgeSession.QueuedMapPayload payload) {
        if (session.pendingMapPayloads.put(payload.javaMapId(), payload) == null) {
            session.pendingMapPayloadOrder.addLast(payload.javaMapId());
        }
        flushPacedDeliveries(session, false);
        ensureDeliveryFlushScheduled(session);
    }

    private static void enqueueItemFrameUpdate(BridgeSession session, BridgeSession.QueuedItemFrameUpdate update) {
        if (session.pendingItemFrameUpdates.put(update.posKey(), update) == null) {
            session.pendingItemFrameOrder.addLast(update.posKey());
        }
        flushPacedDeliveries(session, false);
        ensureDeliveryFlushScheduled(session);
    }

    private static void enqueueSkinRefresh(BridgeSession session, UUID javaUuid) {
        if (session.pendingSkinRefreshSet.add(javaUuid)) {
            session.pendingSkinRefreshOrder.addLast(javaUuid);
        }
        flushPacedDeliveries(session, false);
        ensureDeliveryFlushScheduled(session);
    }

    private static void ensureDeliveryFlushScheduled(BridgeSession session) {
        if (!session.javaChannel.isActive()) {
            return;
        }
        boolean hasMore = !session.pendingMapRequestOrder.isEmpty()
                || !session.pendingMapPayloadOrder.isEmpty()
                || !session.pendingItemFrameOrder.isEmpty()
                || !session.pendingSkinRefreshOrder.isEmpty();
        if (!hasMore) {
            return;
        }
        if (session.deliveryFlushTask == null || session.deliveryFlushTask.isDone()) {
            session.deliveryFlushTask = session.javaChannel.eventLoop().scheduleAtFixedRate(() -> {
                if (!session.javaChannel.isActive()) {
                    session.cancelDeliveryFlushTask();
                    return;
                }
                flushPacedDeliveries(session, false);
                boolean empty = session.pendingMapRequestOrder.isEmpty()
                        && session.pendingMapPayloadOrder.isEmpty()
                        && session.pendingItemFrameOrder.isEmpty()
                        && session.pendingSkinRefreshOrder.isEmpty();
                if (empty) {
                    session.cancelDeliveryFlushTask();
                }
            }, 50, 50, TimeUnit.MILLISECONDS);
        }
    }

    public static void flushAllQueuedDeliveriesForTest(BridgeSession session) {
        flushPacedDeliveries(session, true);
    }

    private static void flushPacedDeliveries(BridgeSession session, boolean ignoreBudget) {
        if (!session.javaChannel.isActive()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - session.deliveryWindowStartMs >= 48L) {
            session.deliveryWindowStartMs = now;
            session.windowMapsSent = 0;
            session.windowMapRequestsSent = 0;
            session.windowFramesSent = 0;
            session.windowSkinRefreshesSent = 0;
        }

        // 1. Outgoing PE MAP_INFO_REQUEST pacing
        while (!session.pendingMapRequestOrder.isEmpty()
                && (ignoreBudget || session.windowMapRequestsSent < MAX_MAP_REQS_PER_WINDOW)) {
            Long peMapId = session.pendingMapRequestOrder.pollFirst();
            if (peMapId == null) {
                break;
            }
            session.pendingMapRequestSet.remove(peMapId);
            ByteBuf req = session.javaChannel.alloc().buffer(10);
            req.writeByte(PePacketIds.wireId(session.peVersion, LogicalPacket.MAP_INFO_REQUEST));
            req.writeLong(peMapId);
            session.sendToPe(req, true);
            session.windowMapRequestsSent++;
        }

        // 2. Java ItemFrame spawn + metadata pacing
        while (!session.pendingItemFrameOrder.isEmpty()
                && (ignoreBudget || session.windowFramesSent < MAX_FRAMES_PER_WINDOW)) {
            Long posKey = session.pendingItemFrameOrder.pollFirst();
            if (posKey == null) {
                break;
            }
            BridgeSession.QueuedItemFrameUpdate frame = session.pendingItemFrameUpdates.remove(posKey);
            if (frame == null) {
                continue;
            }
            sendQueuedItemFramePackets(session, frame);
            session.windowFramesSent++;
        }

        // 3. Java 0x34 PLAY_CB_MAP delivery pacing
        while (!session.pendingMapPayloadOrder.isEmpty()
                && (ignoreBudget || session.windowMapsSent < MAX_MAPS_PER_WINDOW)) {
            Short javaMapId = session.pendingMapPayloadOrder.pollFirst();
            if (javaMapId == null) {
                break;
            }
            BridgeSession.QueuedMapPayload payload = session.pendingMapPayloads.remove(javaMapId);
            if (payload == null) {
                continue;
            }
            if (Objects.equals(session.lastSentMapDigestByJavaId.get(javaMapId), payload.contentDigest())) {
                continue;
            }
            session.lastSentMapDigestByJavaId.put(javaMapId, payload.contentDigest());
            ByteBuf mapPkt = session.javaChannel.alloc().buffer(24 + payload.colors().length);
            JavaVarIntCodec.writeVarInt(mapPkt, JavaPacketIds.PLAY_CB_MAP);
            JavaVarIntCodec.writeVarInt(mapPkt, payload.javaMapId() & 0x7FFF);
            mapPkt.writeByte(payload.scale());
            JavaVarIntCodec.writeVarInt(mapPkt, 0);
            mapPkt.writeByte(payload.width() & 0xFF);
            mapPkt.writeByte(payload.height() & 0xFF);
            mapPkt.writeByte(payload.xOffset() & 0xFF);
            mapPkt.writeByte(payload.yOffset() & 0xFF);
            JavaVarIntCodec.writeVarInt(mapPkt, payload.colors().length);
            mapPkt.writeBytes(payload.colors());
            session.sendToJava(mapPkt);
            session.windowMapsSent++;
        }

        // 4. Async skin respawn pacing
        while (!session.pendingSkinRefreshOrder.isEmpty()
                && (ignoreBudget || session.windowSkinRefreshesSent < MAX_SKIN_REFRESHES_PER_WINDOW)) {
            UUID javaUuid = session.pendingSkinRefreshOrder.pollFirst();
            if (javaUuid == null) {
                break;
            }
            session.pendingSkinRefreshSet.remove(javaUuid);
            applySkinRefreshToJava(session, javaUuid);
            session.windowSkinRefreshesSent++;
        }
    }

    private static void sendQueuedItemFramePackets(BridgeSession session, BridgeSession.QueuedItemFrameUpdate frame) {
        if (frame.spawnNeeded()) {
            ByteBuf spawn = session.javaChannel.alloc().buffer(36);
            JavaVarIntCodec.writeVarInt(spawn, JavaPacketIds.PLAY_CB_SPAWN_OBJECT);
            JavaVarIntCodec.writeVarInt(spawn, frame.frameEid());
            spawn.writeByte(71); // ItemFrame
            spawn.writeInt(frame.bx() * 32 + 16);
            spawn.writeInt(frame.by() * 32 + 16);
            spawn.writeInt(frame.bz() * 32 + 16);
            spawn.writeByte(0);
            spawn.writeByte((byte) (frame.javaFacing() * 64));
            spawn.writeInt(frame.javaFacing());
            if (frame.javaFacing() > 0) {
                spawn.writeShort(0);
                spawn.writeShort(0);
                spawn.writeShort(0);
            }
            session.sendToJava(spawn);
        }

        session.spawnedItemFrameMetadata.put(frame.posKey(), frame);

        ByteBuf meta = session.javaChannel.alloc().buffer(24);
        JavaVarIntCodec.writeVarInt(meta, JavaPacketIds.PLAY_CB_ENTITY_METADATA);
        JavaVarIntCodec.writeVarInt(meta, frame.frameEid());
        meta.writeByte((5 << 5) | 8);
        ItemStack.writeJavaSlot(meta, frame.frameItem());
        meta.writeByte((0 << 5) | 9);
        meta.writeByte(frame.rotation());
        meta.writeByte(0x7F);
        session.sendToJava(meta);
    }

    private static String flattenHudLines(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String normalized = raw.replace("\r\n", "\n").replace('\r', '\n');
        if (normalized.indexOf('\n') < 0) {
            return normalized;
        }
        String[] parts = normalized.split("\n+");
        StringBuilder sb = new StringBuilder(normalized.length());
        for (String part : parts) {
            String trimmed = part.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(" \u00A78| \u00A7r");
            }
            sb.append(trimmed);
        }
        return sb.toString();
    }

    private static void handlePeBlockEntityCompound(
            BridgeSession session, int bx, int by, int bz, Map<String, Object> tag
    ) {
        String id = PeNbtReader.getString(tag, "id", "");
        if ("ItemFrame".equalsIgnoreCase(id)) {
            int peMeta = session.getCachedPeBlockMeta(bx, by, bz);
            int javaFacing = PeMetadata.mapJavaFacingFromPeItemFrameMeta(peMeta);
            long posKey = BridgeSession.blockPosKey(bx, by, bz);
            Integer existingEid = session.itemFrameEntities.get(posKey);
            Integer prevFacing = session.itemFrameFacings.get(posKey);
            if (existingEid != null && prevFacing != null && prevFacing != javaFacing) {
                destroyJavaEntities(session, List.of(existingEid));
                existingEid = null;
            }
            boolean spawnNeeded = false;
            int frameEid;
            if (existingEid == null) {
                frameEid = session.nextSyntheticEntityId();
                session.itemFrameEntities.put(posKey, frameEid);
                session.itemFrameFacings.put(posKey, javaFacing);
                spawnNeeded = true;
            } else {
                frameEid = existingEid;
                BridgeSession.QueuedItemFrameUpdate pending = session.pendingItemFrameUpdates.get(posKey);
                if (pending != null && pending.spawnNeeded()) {
                    spawnNeeded = true;
                }
            }

            Map<String, Object> itemTag = PeNbtReader.getCompound(tag, "Item");
            int itemId = PeNbtReader.getInt(itemTag, "id", 0);
            int count = Math.max(1, PeNbtReader.getInt(itemTag, "Count", 1));
            int damage = PeNbtReader.getInt(itemTag, "Damage", 0);
            ItemStack frameItem = ItemStack.EMPTY;
            long peMapId = -1L;
            if (itemId == 358) {
                Map<String, Object> innerTag = PeNbtReader.getCompound(itemTag, "tag");
                peMapId = PeNbtReader.getLong(innerTag, "map_uuid",
                        PeNbtReader.getLong(innerTag, "map_id", damage));
                short javaMapId = session.resolveJavaMapId(peMapId);
                session.itemFramePeMapIds.put(posKey, peMapId);
                if (!session.lastSentMapDigestByJavaId.containsKey(javaMapId)) {
                    session.requestedPeMapIds.remove(peMapId);
                }
                enqueueMapInfoRequest(session, peMapId);
                frameItem = ItemStack.of(358, count, javaMapId & 0x7FFF);
            } else {
                session.itemFramePeMapIds.remove(posKey);
                if (itemId > 0) {
                    frameItem = ItemStack.of(itemId, count, damage).toJavaCompatible(session.blockTranslator);
                }
            }

            int rotation = PeNbtReader.getInt(tag, "ItemRotation", 0) & 0x07;
            enqueueItemFrameUpdate(session, new BridgeSession.QueuedItemFrameUpdate(
                    posKey, frameEid, bx, by, bz, javaFacing, spawnNeeded, frameItem, rotation, peMapId
            ));
        } else if ("Sign".equalsIgnoreCase(id)) {
            ByteBuf sign = session.javaChannel.alloc().buffer(96);
            JavaVarIntCodec.writeVarInt(sign, JavaPacketIds.PLAY_CB_UPDATE_SIGN);
            sign.writeLong(JavaVarIntCodec.encodePosition(bx, by, bz));
            for (int i = 1; i <= 4; i++) {
                JsonObject line = new JsonObject();
                line.addProperty("text", clampChars(PeNbtReader.getString(tag, "Text" + i, ""), 128));
                JavaVarIntCodec.writeString(sign, line.toString());
            }
            session.sendToJava(sign);
        }
    }

    private static List<Integer> spawnHologramLines(
            BridgeSession session, double x, double baseY, double z, String rawText, boolean aboveEntity
    ) {
        String[] lines = rawText.split("\n", -1);
        List<String> visibleLines = new ArrayList<>(lines.length);
        for (String line : lines) {
            if (!line.isEmpty()) {
                visibleLines.add(line);
            }
        }
        if (visibleLines.isEmpty()) {
            return Collections.emptyList();
        }
        List<Integer> ids = new ArrayList<>(visibleLines.size());
        int n = visibleLines.size();
        for (int i = 0; i < n; i++) {
            int standId = session.nextSyntheticEntityId();
            ids.add(standId);
            double lineY = computeHologramLineY(baseY, i, n, aboveEntity);

            ByteBuf mob = session.javaChannel.alloc().buffer(96);
            JavaVarIntCodec.writeVarInt(mob, JavaPacketIds.PLAY_CB_SPAWN_MOB);
            JavaVarIntCodec.writeVarInt(mob, standId);
            mob.writeByte(30); // ArmorStand
            mob.writeInt((int) Math.floor(x * 32.0));
            mob.writeInt((int) Math.floor(lineY * 32.0));
            mob.writeInt((int) Math.floor(z * 32.0));
            mob.writeByte(0);
            mob.writeByte(0);
            mob.writeByte(0);
            mob.writeShort(0);
            mob.writeShort(0);
            mob.writeShort(0);
            mob.writeByte(0); // flags: invisible
            mob.writeByte(0x20);
            mob.writeByte((4 << 5) | 2); // CustomName
            JavaVarIntCodec.writeString(mob, clampChars(visibleLines.get(i), 256));
            mob.writeByte((0 << 5) | 3); // AlwaysShowNameTag
            mob.writeByte(1);
            mob.writeByte((0 << 5) | 10); // ArmorStand flags: Small (0x01) + Marker (0x10)
            mob.writeByte(0x11);
            mob.writeByte(0x7F);
            session.sendToJava(mob);
        }
        return ids;
    }

    private static List<Integer> updateOrRecreateHologramLines(
            BridgeSession session,
            BridgeSession.TrackedEntityState tracked,
            double x,
            double y,
            double z,
            String rawText,
            boolean aboveEntity
    ) {
        String[] rawLines = rawText == null ? new String[0] : rawText.split("\n", -1);
        List<String> visibleLines = new ArrayList<>(rawLines.length);
        for (String line : rawLines) {
            if (!line.isEmpty()) {
                visibleLines.add(line);
            }
        }
        List<Integer> existingIds = tracked.hologramArmorStandIds();
        if (visibleLines.size() == existingIds.size() && !visibleLines.isEmpty()) {
            for (int i = 0; i < existingIds.size(); i++) {
                ByteBuf meta = session.javaChannel.alloc().buffer(64);
                JavaVarIntCodec.writeVarInt(meta, JavaPacketIds.PLAY_CB_ENTITY_METADATA);
                JavaVarIntCodec.writeVarInt(meta, existingIds.get(i));
                meta.writeByte((4 << 5) | 2);
                JavaVarIntCodec.writeString(meta, clampChars(visibleLines.get(i), 256));
                meta.writeByte((0 << 5) | 3);
                meta.writeByte(1);
                meta.writeByte(0x7F);
                session.sendToJava(meta);
            }
            return existingIds;
        }
        if (!existingIds.isEmpty()) {
            destroyJavaEntities(session, existingIds);
        }
        return spawnHologramLines(session, x, y, z, rawText == null ? "" : rawText, aboveEntity);
    }

    private static void teleportHologramLines(
            BridgeSession session,
            BridgeSession.TrackedEntityState tracked,
            double x,
            double baseY,
            double z,
            boolean forceAbove
    ) {
        List<Integer> ids = tracked.hologramArmorStandIds();
        if (ids.isEmpty()) {
            return;
        }
        boolean above = !tracked.pureHologram() && forceAbove;
        int n = ids.size();
        for (int i = 0; i < n; i++) {
            double lineY = computeHologramLineY(baseY, i, n, above);
            sendJavaEntityTeleport(session, ids.get(i), x, lineY, z, 0f, 0f);
        }
    }

    private static double computeHologramLineY(double baseY, int lineIdx, int totalLines, boolean aboveEntity) {
        double offsetFromBottom = (totalLines - 1 - lineIdx) * 0.28;
        return aboveEntity ? (baseY + 1.85 + offsetFromBottom) : (baseY + offsetFromBottom);
    }

    private static void hideJavaNametagWithTeam(BridgeSession session, String profileName) {
        if (profileName == null || profileName.isEmpty()) {
            return;
        }
        String safeMember = clampChars(profileName, 16);
        String teamName = String.format("npch_%08x", safeMember.hashCode());
        if (!session.hiddenNameTeams.add(teamName)) {
            return;
        }
        ByteBuf team = session.javaChannel.alloc().buffer(80);
        JavaVarIntCodec.writeVarInt(team, JavaPacketIds.PLAY_CB_TEAMS);
        JavaVarIntCodec.writeString(team, teamName);
        team.writeByte(0); // CREATE_TEAM
        JavaVarIntCodec.writeString(team, "");
        JavaVarIntCodec.writeString(team, "");
        JavaVarIntCodec.writeString(team, "");
        team.writeByte(0); // friendlyFire
        JavaVarIntCodec.writeString(team, "never"); // nametagVisibility
        team.writeByte(15); // color
        JavaVarIntCodec.writeVarInt(team, 1); // 1 member
        JavaVarIntCodec.writeString(team, safeMember);
        session.sendToJava(team);
    }

    private static void sendJavaEntityEquipment(BridgeSession session, int eid, int javaSlot, ItemStack stack) {
        ByteBuf eq = session.javaChannel.alloc().buffer(20);
        JavaVarIntCodec.writeVarInt(eq, JavaPacketIds.PLAY_CB_ENTITY_EQUIPMENT);
        JavaVarIntCodec.writeVarInt(eq, eid);
        eq.writeShort(javaSlot);
        ItemStack.writeJavaSlot(eq, stack);
        session.sendToJava(eq);
    }

    private static void sendJavaSimpleEntityFlags(BridgeSession session, int eid, boolean invisible) {
        ByteBuf meta = session.javaChannel.alloc().buffer(10);
        JavaVarIntCodec.writeVarInt(meta, JavaPacketIds.PLAY_CB_ENTITY_METADATA);
        JavaVarIntCodec.writeVarInt(meta, eid);
        meta.writeByte(0);
        meta.writeByte(invisible ? 0x20 : 0x00);
        meta.writeByte(0x7F);
        session.sendToJava(meta);
    }

    private static void sendJavaSimpleEntityFlagsAndName(
            BridgeSession session, int eid, boolean invisible, String nametag, boolean showTag
    ) {
        ByteBuf meta = session.javaChannel.alloc().buffer(48);
        JavaVarIntCodec.writeVarInt(meta, JavaPacketIds.PLAY_CB_ENTITY_METADATA);
        JavaVarIntCodec.writeVarInt(meta, eid);
        meta.writeByte(0);
        meta.writeByte(invisible ? 0x20 : 0x00);
        if (nametag != null) {
            meta.writeByte((4 << 5) | 2);
            JavaVarIntCodec.writeString(meta, clampChars(nametag, 64));
            meta.writeByte((0 << 5) | 3);
            meta.writeByte(showTag ? 1 : 0);
        }
        meta.writeByte(0x7F);
        session.sendToJava(meta);
    }

    private static void destroyJavaEntities(BridgeSession session, List<Integer> entityIds) {
        if (entityIds == null || entityIds.isEmpty()) {
            return;
        }
        ByteBuf pkt = session.javaChannel.alloc().buffer(8 + entityIds.size() * 4);
        JavaVarIntCodec.writeVarInt(pkt, JavaPacketIds.PLAY_CB_DESTROY_ENTITIES);
        JavaVarIntCodec.writeVarInt(pkt, entityIds.size());
        for (int id : entityIds) {
            JavaVarIntCodec.writeVarInt(pkt, id);
        }
        session.sendToJava(pkt);
    }

    private static int normalizePeDimension(int rawDimension) {
        return switch (rawDimension) {
            case 1, -1 -> -1; // PE Nether (1 or -1) -> Java Nether (-1)
            case 2 -> 1;      // PE End (2) -> Java End (1)
            default -> 0;     // Overworld (0)
        };
    }

    private static void destroyItemFramesInChunk(BridgeSession session, int chunkX, int chunkZ) {
        if (session.itemFrameEntities.isEmpty()) {
            return;
        }
        List<Long> keysToRemove = new ArrayList<>();
        List<Integer> eidsToDestroy = new ArrayList<>();
        for (Map.Entry<Long, Integer> entry : session.itemFrameEntities.entrySet()) {
            long posKey = entry.getKey();
            int bx = (int) (posKey >> 38);
            int bz = (int) ((posKey << 38) >> 38);
            if (Math.floorDiv(bx, 16) == chunkX && Math.floorDiv(bz, 16) == chunkZ) {
                keysToRemove.add(posKey);
                eidsToDestroy.add(entry.getValue());
            }
        }
        for (long key : keysToRemove) {
            session.itemFrameEntities.remove(key);
            session.itemFrameFacings.remove(key);
            session.itemFramePeMapIds.remove(key);
            session.spawnedItemFrameMetadata.remove(key);
            session.pendingItemFrameUpdates.remove(key);
        }
        destroyJavaEntities(session, eidsToDestroy);
    }

    private static void scheduleRespawnCompletionFallback(BridgeSession session, long delayMs) {
        session.cancelPendingRespawnFallback();
        session.pendingRespawnFallbackTask = session.javaChannel.eventLoop().schedule(() -> {
            session.pendingRespawnFallbackTask = null;
            if (session.javaChannel.isActive() && (session.clientRequestedRespawn || session.awaitingRespawn)) {
                if (session.health <= 0f) {
                    session.health = 20.0f;
                }
                sendJavaRespawnSequence(session);
            }
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    private static void scheduleNpcTabRemoval(BridgeSession session, UUID javaUuid, long delayMs) {
        if (javaUuid == null || javaUuid.equals(session.uuid) || session.realPlayerJavaUuids.contains(javaUuid)) {
            return;
        }
        final int expectedEpoch = session.currentTabRemovalEpoch(javaUuid);
        session.javaChannel.eventLoop().schedule(() -> {
            if (!session.javaChannel.isActive()) {
                return;
            }
            if (session.currentTabRemovalEpoch(javaUuid) != expectedEpoch) {
                return;
            }
            if (session.realPlayerJavaUuids.contains(javaUuid)) {
                return;
            }
            session.pendingPlayerListRemovals.remove(javaUuid);
            if (session.activePlayerListUuids.contains(javaUuid)) {
                sendJavaPlayerListRemove(session, javaUuid);
            }
            if (!session.javaUuidOwnerEntityId.containsKey(javaUuid)) {
                session.playerListProfiles.remove(javaUuid);
                session.playerDisplayNames.remove(javaUuid);
                session.resolvedPlayerSkins.remove(javaUuid);
            }
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    private static void sendJavaRespawnPacket(BridgeSession session, int dimension, int gamemode) {
        ByteBuf respawn = session.javaChannel.alloc().buffer(20);
        JavaVarIntCodec.writeVarInt(respawn, JavaPacketIds.PLAY_CB_RESPAWN);
        respawn.writeInt(dimension);
        respawn.writeByte(1); // difficulty
        respawn.writeByte(gamemode);
        JavaVarIntCodec.writeString(respawn, "default");
        session.sendToJava(respawn);
    }

    private static void sendJavaHeldItemChange(BridgeSession session) {
        ByteBuf held = session.javaChannel.alloc().buffer(4);
        JavaVarIntCodec.writeVarInt(held, JavaPacketIds.PLAY_CB_HELD_ITEM_CHANGE);
        held.writeByte(session.inventoryWindow.getHeldHotbarSlot());
        session.sendToJava(held);
    }

    private static void sendJavaMovementSpeedAttribute(BridgeSession session, float speed) {
        int selfJavaEid = session.resolveJavaEntityId(session.entityId);
        ByteBuf pkt = session.javaChannel.alloc().buffer(48);
        JavaVarIntCodec.writeVarInt(pkt, JavaPacketIds.PLAY_CB_ENTITY_PROPERTIES);
        JavaVarIntCodec.writeVarInt(pkt, selfJavaEid);
        pkt.writeInt(1);
        JavaVarIntCodec.writeString(pkt, "generic.movementSpeed");
        pkt.writeDouble((double) speed);
        JavaVarIntCodec.writeVarInt(pkt, 0);
        session.sendToJava(pkt);
    }

    private static int mapPeEffectToJava(int peEffectId) {
        if (peEffectId == 24) {
            return 19; // Fatal Poison -> Poison in Java 1.8.8
        }
        return (peEffectId >= 1 && peEffectId <= 23) ? peEffectId : -1;
    }

    private static void sendJavaEntityEffect(
            BridgeSession session, int javaEid, int peEffectId, int amplifier, int durationTicks, boolean showParticles
    ) {
        int javaEffectId = mapPeEffectToJava(peEffectId);
        if (javaEffectId < 0) {
            return;
        }
        ByteBuf pkt = session.javaChannel.alloc().buffer(16);
        JavaVarIntCodec.writeVarInt(pkt, JavaPacketIds.PLAY_CB_ENTITY_EFFECT);
        JavaVarIntCodec.writeVarInt(pkt, javaEid);
        pkt.writeByte(javaEffectId & 0xFF);
        pkt.writeByte(Math.max(0, Math.min(127, amplifier)));
        JavaVarIntCodec.writeVarInt(pkt, Math.max(0, durationTicks));
        pkt.writeBoolean(!showParticles); // Java 1.8.8 boolean is hideParticles
        session.sendToJava(pkt);
    }

    private static void sendJavaRemoveEntityEffect(BridgeSession session, int javaEid, int peEffectId) {
        int javaEffectId = mapPeEffectToJava(peEffectId);
        if (javaEffectId < 0) {
            return;
        }
        ByteBuf pkt = session.javaChannel.alloc().buffer(8);
        JavaVarIntCodec.writeVarInt(pkt, JavaPacketIds.PLAY_CB_REMOVE_ENTITY_EFFECT);
        JavaVarIntCodec.writeVarInt(pkt, javaEid);
        pkt.writeByte(javaEffectId & 0xFF);
        session.sendToJava(pkt);
    }

    private static void reemitActiveSelfEffects(BridgeSession session) {
        if (session.activeSelfEffects.isEmpty()) {
            return;
        }
        int selfJavaEid = session.resolveJavaEntityId(session.entityId);
        for (BridgeSession.ActivePotionEffect eff : session.activeSelfEffects.values()) {
            sendJavaEntityEffect(session, selfJavaEid, eff.effectId(), eff.amplifier(), eff.durationTicks(), eff.particles());
        }
    }

    private static int mapPeEntityTypeToJavaObject(int peType) {
        return switch (peType) {
            case 65 -> 50; // Primed TNT
            case 66 -> 70; // Falling Block
            case 68 -> 75; // Thrown Exp Bottle
            case 71 -> 51; // Ender Crystal
            case 72 -> 76; // Firework Rocket
            case 77 -> 90; // Fishing Hook
            case 80 -> 60; // Arrow
            case 81 -> 61; // Snowball
            case 82 -> 62; // Egg
            case 83 -> 1;  // Painting fallback
            case 84, 96, 97, 98 -> 10; // Minecart & variants
            case 85 -> 63; // Large Fireball
            case 86 -> 73; // Thrown Potion
            case 87 -> 65; // Ender Pearl
            case 88 -> 77; // Leash Knot
            case 89 -> 66; // Wither Skull
            case 90 -> 1;  // Boat
            case 91 -> 72; // Eye of Ender
            case 93 -> 60; // Lightning fallback
            case 94 -> 64; // Small Fireball
            default -> 0;
        };
    }

    private static int resolveJavaObjectData(int peType) {
        return switch (peType) {
            case 66 -> 12; // Falling Block (Sand)
            case 68, 72, 77, 80, 81, 82, 85, 86, 87, 89, 91, 94 -> 1; // Projectiles carry velocity when data > 0
            case 96 -> 5;  // Hopper Minecart
            case 97 -> 3;  // TNT Minecart
            case 98 -> 1;  // Chest Minecart
            default -> 0;
        };
    }

    private static int mapPeEntityTypeToJava(int peType) {
        return switch (peType) {
            case 10 -> 93;  // Chicken
            case 11 -> 92;  // Cow
            case 12 -> 90;  // Pig
            case 13 -> 91;  // Sheep
            case 14 -> 95;  // Wolf
            case 15 -> 120; // Villager
            case 16 -> 96;  // Mooshroom
            case 17 -> 94;  // Squid
            case 18 -> 101; // Rabbit
            case 19 -> 65;  // Bat
            case 20 -> 99;  // Iron Golem
            case 21 -> 97;  // Snow Golem
            case 22 -> 98;  // Ocelot
            case 23, 24, 25, 26, 27 -> 100; // Horse / Donkey / Mule / Skeleton Horse / Zombie Horse
            case 32 -> 54;  // Zombie
            case 33 -> 50;  // Creeper
            case 34 -> 51;  // Skeleton
            case 35 -> 52;  // Spider
            case 36 -> 57;  // Zombie Pigman
            case 37 -> 55;  // Slime
            case 38 -> 58;  // Enderman
            case 39 -> 60;  // Silverfish
            case 40 -> 59;  // Cave Spider
            case 41 -> 56;  // Ghast
            case 42 -> 62;  // Magma Cube
            case 43 -> 61;  // Blaze
            case 44 -> 54;  // Zombie Villager
            case 45 -> 66;  // Witch
            case 46 -> 51;  // Stray -> Skeleton
            case 47 -> 54;  // Husk -> Zombie
            case 48 -> 51;  // Wither Skeleton -> Skeleton
            case 49, 50 -> 68; // Guardian / Elder Guardian
            case 52 -> 64;  // Wither
            case 53 -> 63;  // Ender Dragon
            case 54 -> 69;  // Shulker -> Endermite/Silverfish fallback (Java 1.8 has no Shulker)
            case 55 -> 67;  // Endermite
            default -> 90;
        };
    }
}
