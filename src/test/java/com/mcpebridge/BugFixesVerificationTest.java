package com.mcpebridge;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mcpebridge.config.ProxyConfig;
import com.mcpebridge.inventory.ItemStack;
import com.mcpebridge.inventory.RecipeRegistry;
import com.mcpebridge.network.java.JavaServerHandler;
import com.mcpebridge.network.java.JavaVarIntCodec;
import com.mcpebridge.network.raknet.RakNetConstants;
import com.mcpebridge.network.raknet.RakNetServerPinger;
import com.mcpebridge.protocol.java.JavaPacketIds;
import com.mcpebridge.protocol.pe.PePacketIds;
import com.mcpebridge.protocol.pe.PePacketIds.LogicalPacket;
import com.mcpebridge.protocol.pe.PeProtocolVersion;
import com.mcpebridge.registry.BlockPaletteTranslator;
import com.mcpebridge.session.BridgeSession;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import org.junit.jupiter.api.Test;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class BugFixesVerificationTest {

    @Test
    void respawnTogglesDimensionResendsCachedChunksAndDoesNotTeleportToDeathLocation() {
        ProxyConfig cfg = ProxyConfig.load(new String[0]);
        EmbeddedChannel fakeJava = new EmbeddedChannel();
        BridgeSession session = new BridgeSession(fakeJava, cfg, BlockPaletteTranslator.createDefault(), RecipeRegistry.createDefault());
        List<ByteBuf> peSent = new ArrayList<>();
        session.testPeOutboundSink = peSent::add;

        try {
            // 1. Simulate player logged in at Overworld (dim=0) with spawn chunk (6, -4) cached
            session.dimension = 0;
            session.entityId = 10L;
            session.spawnChunkX = 6;
            session.spawnChunkZ = -4;
            session.x = 250.5; // Death coords far from spawn (100, 72, -50)
            session.y = 12.0;
            session.z = 250.5;

            ByteBuf cachedChunk = Unpooled.buffer();
            JavaVarIntCodec.writeVarInt(cachedChunk, JavaPacketIds.PLAY_CB_CHUNK_DATA);
            cachedChunk.writeInt(6);
            cachedChunk.writeInt(-4);
            cachedChunk.writeBoolean(true);
            cachedChunk.writeShort(0);
            JavaVarIntCodec.writeVarInt(cachedChunk, 0);
            byte[] chunkBytes = new byte[cachedChunk.readableBytes()];
            cachedChunk.readBytes(chunkBytes);
            cachedChunk.release();
            session.cacheJavaChunkPacket(6, -4, chunkBytes);

            // 2. Player dies at (250.5, 12.0, 250.5)
            ByteBuf dead = Unpooled.buffer();
            dead.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.SET_HEALTH));
            dead.writeInt(0);
            PacketBridgeHelper.pe(session, dead);
            drainPacketIds(fakeJava);

            // 3. Java clicks Respawn
            ByteBuf clientResp = Unpooled.buffer();
            JavaVarIntCodec.writeVarInt(clientResp, JavaPacketIds.PLAY_SB_CLIENT_STATUS);
            JavaVarIntCodec.writeVarInt(clientResp, 0);
            PacketBridgeHelper.java(session, clientResp);

            // 4. Server sends SET_HEALTH(20) BEFORE PE RESPAWN(spawn) -> must NOT immediately emit PLAY_CB_RESPAWN at death coords
            ByteBuf heal = Unpooled.buffer();
            heal.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.SET_HEALTH));
            heal.writeInt(20);
            PacketBridgeHelper.pe(session, heal);
            List<Integer> beforeRespawn = drainPacketIds(fakeJava);
            assertFalse(beforeRespawn.contains(JavaPacketIds.PLAY_CB_RESPAWN),
                    "SET_HEALTH must wait for PE RESPAWN spawn coords instead of respawning at death location");

            // 5. Server sends PE RESPAWN(100.5, 72.0, -50.25)
            ByteBuf peResp = Unpooled.buffer();
            peResp.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.RESPAWN));
            peResp.writeFloat(100.5f);
            peResp.writeFloat(72.0f);
            peResp.writeFloat(-50.25f);
            PacketBridgeHelper.pe(session, peResp);

            List<Integer> respawnDims = new ArrayList<>();
            int chunkResentCount = 0;
            double posLookX = Double.NaN;
            double posLookY = Double.NaN;
            double posLookZ = Double.NaN;
            ByteBuf out;
            while ((out = fakeJava.readOutbound()) != null) {
                try {
                    int pid = JavaVarIntCodec.readVarInt(out);
                    if (pid == JavaPacketIds.PLAY_CB_RESPAWN) {
                        respawnDims.add(out.readInt());
                    } else if (pid == JavaPacketIds.PLAY_CB_CHUNK_DATA) {
                        chunkResentCount++;
                    } else if (pid == JavaPacketIds.PLAY_CB_PLAYER_POS_LOOK) {
                        posLookX = out.readDouble();
                        posLookY = out.readDouble();
                        posLookZ = out.readDouble();
                    }
                } finally {
                    out.release();
                }
            }

            assertEquals(List.of(1, 0), respawnDims,
                    "Must emit 2-step PLAY_CB_RESPAWN dimension toggle (1 -> 0) so Java 1.8.8 closes loading screen and unlocks chat");
            assertEquals(1, chunkResentCount, "Must re-send cached spawn chunk after world reset");
            assertEquals(100.5, posLookX, 0.01);
            assertEquals(72.0, posLookY, 0.01);
            assertEquals(-50.25, posLookZ, 0.01);
        } finally {
            for (ByteBuf b : peSent) b.release();
            session.closeAll("test end");
            fakeJava.finishAndReleaseAll();
        }
    }

    @Test
    void mapsFishingHooksXpOrbsProjectilesLightningAnd015MobsWithoutPigFallback() {
        ProxyConfig cfg = ProxyConfig.load(new String[]{"--pe-version", "0.15.10"});
        EmbeddedChannel fakeJava = new EmbeddedChannel();
        BridgeSession session = new BridgeSession(fakeJava, cfg, BlockPaletteTranslator.createDefault(), RecipeRegistry.createDefault());

        try {
            // Fishing Hook (PE 77) -> SpawnObject type 90
            sendPeAddEntity(session, 5001L, 77);
            ByteBuf hookPkt = fakeJava.readOutbound();
            assertNotNull(hookPkt);
            try {
                assertEquals(JavaPacketIds.PLAY_CB_SPAWN_OBJECT, JavaVarIntCodec.readVarInt(hookPkt));
                assertEquals(5001, JavaVarIntCodec.readVarInt(hookPkt));
                assertEquals(90, hookPkt.readUnsignedByte(), "Fishing hook must be SpawnObject 90, never Pig mob");
            } finally {
                hookPkt.release();
            }

            // XP Orb (PE 69) -> PLAY_CB_SPAWN_EXPERIENCE_ORB (0x11)
            sendPeAddEntity(session, 5002L, 69);
            ByteBuf xpPkt = fakeJava.readOutbound();
            assertNotNull(xpPkt);
            try {
                assertEquals(JavaPacketIds.PLAY_CB_SPAWN_EXPERIENCE_ORB, JavaVarIntCodec.readVarInt(xpPkt));
                assertEquals(5002, JavaVarIntCodec.readVarInt(xpPkt));
            } finally {
                xpPkt.release();
            }

            // EnderPearl (PE 87) -> SpawnObject 65
            sendPeAddEntity(session, 5003L, 87);
            ByteBuf pearlPkt = fakeJava.readOutbound();
            assertNotNull(pearlPkt);
            try {
                assertEquals(JavaPacketIds.PLAY_CB_SPAWN_OBJECT, JavaVarIntCodec.readVarInt(pearlPkt));
                JavaVarIntCodec.readVarInt(pearlPkt);
                assertEquals(65, pearlPkt.readUnsignedByte());
            } finally {
                pearlPkt.release();
            }

            // ExpBottle (PE 68) -> SpawnObject 75
            sendPeAddEntity(session, 5004L, 68);
            ByteBuf expBottlePkt = fakeJava.readOutbound();
            assertNotNull(expBottlePkt);
            try {
                assertEquals(JavaPacketIds.PLAY_CB_SPAWN_OBJECT, JavaVarIntCodec.readVarInt(expBottlePkt));
                JavaVarIntCodec.readVarInt(expBottlePkt);
                assertEquals(75, expBottlePkt.readUnsignedByte());
            } finally {
                expBottlePkt.release();
            }

            // Lightning Bolt (PE 93) -> PLAY_CB_SPAWN_GLOBAL_ENTITY (0x2C)
            sendPeAddEntity(session, 5005L, 93);
            ByteBuf lightningPkt = fakeJava.readOutbound();
            assertNotNull(lightningPkt);
            try {
                assertEquals(JavaPacketIds.PLAY_CB_SPAWN_GLOBAL_ENTITY, JavaVarIntCodec.readVarInt(lightningPkt));
                JavaVarIntCodec.readVarInt(lightningPkt);
                assertEquals(1, lightningPkt.readUnsignedByte());
            } finally {
                lightningPkt.release();
            }

            // 0.15 Stray (PE 46) -> Skeleton 51 (not Pig 90)
            sendPeAddEntity(session, 5006L, 46);
            ByteBuf strayPkt = fakeJava.readOutbound();
            assertNotNull(strayPkt);
            try {
                assertEquals(JavaPacketIds.PLAY_CB_SPAWN_MOB, JavaVarIntCodec.readVarInt(strayPkt));
                JavaVarIntCodec.readVarInt(strayPkt);
                assertEquals(51, strayPkt.readUnsignedByte());
            } finally {
                strayPkt.release();
            }
            drainPacketIds(fakeJava);

            // 0.15 Husk (PE 47) -> Zombie 54 (not Pig 90)
            sendPeAddEntity(session, 5007L, 47);
            ByteBuf huskPkt = fakeJava.readOutbound();
            assertNotNull(huskPkt);
            try {
                assertEquals(JavaPacketIds.PLAY_CB_SPAWN_MOB, JavaVarIntCodec.readVarInt(huskPkt));
                JavaVarIntCodec.readVarInt(huskPkt);
                assertEquals(54, huskPkt.readUnsignedByte());
            } finally {
                huskPkt.release();
            }
        } finally {
            session.closeAll("test end");
            fakeJava.finishAndReleaseAll();
        }
    }

    @Test
    void handlesWorldSwitch64BitEntityIdsInvisibleMobInteractionAndItemFrameReload() {
        ProxyConfig cfg = ProxyConfig.load(new String[0]);
        EmbeddedChannel fakeJava = new EmbeddedChannel();
        BridgeSession session = new BridgeSession(fakeJava, cfg, BlockPaletteTranslator.createDefault(), RecipeRegistry.createDefault());
        List<ByteBuf> peSent = new ArrayList<>();
        session.testPeOutboundSink = peSent::add;
        session.entityId = 10L;

        try {
            // 1. Spawn NPC with 64-bit PE entityId (> Integer.MAX_VALUE)
            long largePeEid = 0x0000_0005_1234_5678L;
            UUID npcUuid = UUID.randomUUID();
            ByteBuf addNpc = Unpooled.buffer();
            addNpc.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.ADD_PLAYER));
            addNpc.writeLong(npcUuid.getMostSignificantBits());
            addNpc.writeLong(npcUuid.getLeastSignificantBits());
            writePeString(addNpc, "ArenaNPC");
            addNpc.writeLong(largePeEid);
            addNpc.writeFloat(10f);
            addNpc.writeFloat(64f);
            addNpc.writeFloat(10f);
            for (int i = 0; i < 6; i++) addNpc.writeFloat(0f);
            ItemStack.writePeSlot(addNpc, ItemStack.EMPTY);
            addNpc.writeByte(0x7F);
            PacketBridgeHelper.pe(session, addNpc);

            int mappedJavaEid = session.resolveJavaEntityId(largePeEid);
            assertTrue(mappedJavaEid > 0);
            drainPacketIds(fakeJava);

            // Interact via Java EID -> PE receives exact 64-bit largePeEid
            ByteBuf use = Unpooled.buffer();
            JavaVarIntCodec.writeVarInt(use, JavaPacketIds.PLAY_SB_USE_ENTITY);
            JavaVarIntCodec.writeVarInt(use, mappedJavaEid);
            JavaVarIntCodec.writeVarInt(use, 0);
            PacketBridgeHelper.java(session, use);

            assertEquals(1, peSent.size());
            assertEquals(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.INTERACT), peSent.get(0).readUnsignedByte());
            peSent.get(0).readUnsignedByte();
            assertEquals(largePeEid, peSent.get(0).readLong(), "Must preserve exact 64-bit PE entityId on USE_ENTITY");
            peSent.clear();

            // 2. Invisible SET_ENTITY_DATA on a regular mob must NOT turn it into an unclickable pure hologram
            sendPeAddEntity(session, 9001L, 33); // Creeper
            drainPacketIds(fakeJava);

            ByteBuf meta = Unpooled.buffer();
            meta.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.SET_ENTITY_DATA));
            meta.writeLong(9001L);
            meta.writeByte((0 << 5) | 0);
            meta.writeByte(0x20); // invisible flag
            meta.writeByte((4 << 5) | 2);
            byte[] tagBytes = "BossCreeper".getBytes(StandardCharsets.UTF_8);
            meta.writeShortLE(tagBytes.length);
            meta.writeBytes(tagBytes);
            meta.writeByte(0x7F);
            PacketBridgeHelper.pe(session, meta);
            List<Integer> metaOut = drainPacketIds(fakeJava);
            assertFalse(metaOut.contains(JavaPacketIds.PLAY_CB_DESTROY_ENTITIES),
                    "Existing clickable mob must not be destroyed into pure hologram");
            assertFalse(session.trackedEntities.get(9001L).pureHologram());

            // 3. Old world ItemFrame at (2, 64, 2) must be cleared on CHANGE_DIMENSION / FULL_CHUNK_DATA reload
            long posKey = BridgeSession.blockPosKey(2, 64, 2);
            session.itemFrameEntities.put(posKey, 1999999);
            session.requestedPeMapIds.add(555L);

            ByteBuf chgDim = Unpooled.buffer();
            chgDim.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.CHANGE_DIMENSION));
            chgDim.writeByte(1); // Nether (-1)
            chgDim.writeFloat(0f);
            chgDim.writeFloat(70f);
            chgDim.writeFloat(0f);
            PacketBridgeHelper.pe(session, chgDim);

            assertEquals(-1, session.dimension);
            assertTrue(session.trackedEntities.isEmpty(), "CHANGE_DIMENSION must clear previous world entities");
            assertTrue(session.itemFrameEntities.isEmpty(), "CHANGE_DIMENSION must clear previous world ItemFrames");
            assertTrue(session.requestedPeMapIds.isEmpty(), "CHANGE_DIMENSION must allow maps to be re-requested in new world");
            assertTrue(drainPacketIds(fakeJava).contains(JavaPacketIds.PLAY_CB_RESPAWN));
        } finally {
            for (ByteBuf b : peSent) b.release();
            session.closeAll("test end");
            fakeJava.finishAndReleaseAll();
        }
    }

    @Test
    void filtersNpcsFromTabWhileKeepingRealPlayersVisible() {
        ProxyConfig cfg = ProxyConfig.load(new String[0]);
        EmbeddedChannel fakeJava = new EmbeddedChannel();
        BridgeSession session = new BridgeSession(fakeJava, cfg, BlockPaletteTranslator.createDefault(), RecipeRegistry.createDefault());
        session.entityId = 10L;

        try {
            // 1. Real player joins via PLAYER_LIST ADD and spawns -> stays in TAB
            UUID realUuid = UUID.randomUUID();
            ByteBuf plAdd = Unpooled.buffer();
            plAdd.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.PLAYER_LIST));
            plAdd.writeByte(0); // ADD
            plAdd.writeInt(1);
            plAdd.writeLong(realUuid.getMostSignificantBits());
            plAdd.writeLong(realUuid.getLeastSignificantBits());
            plAdd.writeLong(200L);
            writePeString(plAdd, "RealPlayer");
            writePeString(plAdd, "Standard_Custom");
            plAdd.writeShort(0);
            PacketBridgeHelper.pe(session, plAdd);
            drainPacketIds(fakeJava);

            // 2. NPC spawns via ADD_PLAYER without PLAYER_LIST -> added transiently for skin, then auto-removed from TAB after 600ms
            UUID npcUuid = UUID.randomUUID();
            ByteBuf addNpc = Unpooled.buffer();
            addNpc.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.ADD_PLAYER));
            addNpc.writeLong(npcUuid.getMostSignificantBits());
            addNpc.writeLong(npcUuid.getLeastSignificantBits());
            writePeString(addNpc, "LobbyNpc");
            addNpc.writeLong(201L);
            addNpc.writeFloat(0f);
            addNpc.writeFloat(64f);
            addNpc.writeFloat(0f);
            for (int i = 0; i < 6; i++) addNpc.writeFloat(0f);
            ItemStack.writePeSlot(addNpc, ItemStack.EMPTY);
            addNpc.writeByte(0x7F);
            PacketBridgeHelper.pe(session, addNpc);
            drainPacketIds(fakeJava);

            assertTrue(session.activePlayerListUuids.contains(realUuid));
            assertTrue(session.activePlayerListUuids.contains(npcUuid));

            fakeJava.advanceTimeBy(700, TimeUnit.MILLISECONDS);
            fakeJava.runScheduledPendingTasks();
            List<Integer> afterDelay = drainPacketIds(fakeJava);

            assertTrue(afterDelay.contains(JavaPacketIds.PLAY_CB_PLAYER_LIST_ITEM),
                    "NPC must be removed from Java TAB list after initial spawn skin grace window");
            assertTrue(session.activePlayerListUuids.contains(realUuid), "Real player must remain in TAB list");
            assertFalse(session.activePlayerListUuids.contains(npcUuid), "NPC must no longer be in TAB list");
            assertTrue(session.spawnedRemotePlayers.containsKey(201L), "NPC entity itself must remain spawned in world");
        } finally {
            session.closeAll("test end");
            fakeJava.finishAndReleaseAll();
        }
    }

    @Test
    void translatesPotionEffectsAddModifyRemoveAndReemitsOnDimensionSwitch() {
        ProxyConfig cfg = ProxyConfig.load(new String[0]);
        EmbeddedChannel fakeJava = new EmbeddedChannel();
        BridgeSession session = new BridgeSession(fakeJava, cfg, BlockPaletteTranslator.createDefault(), RecipeRegistry.createDefault());
        session.entityId = 10L;

        try {
            // 1. Add Night Vision (16), amplifier=0, particles=false, duration=2400 ticks
            ByteBuf addNv = Unpooled.buffer();
            addNv.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.MOB_EFFECT));
            addNv.writeLong(10L);
            addNv.writeByte(1); // EVENT_ADD
            addNv.writeByte(16); // NIGHT_VISION
            addNv.writeByte(0);  // amplifier
            addNv.writeByte(0);  // particles = false -> Java hideParticles = true
            addNv.writeInt(2400);
            PacketBridgeHelper.pe(session, addNv);

            ByteBuf effOut = fakeJava.readOutbound();
            assertNotNull(effOut);
            try {
                assertEquals(JavaPacketIds.PLAY_CB_ENTITY_EFFECT, JavaVarIntCodec.readVarInt(effOut));
                assertEquals(10, JavaVarIntCodec.readVarInt(effOut));
                assertEquals(16, effOut.readUnsignedByte());
                assertEquals(0, effOut.readByte());
                assertEquals(2400, JavaVarIntCodec.readVarInt(effOut));
                assertTrue(effOut.readBoolean(), "Java hideParticles must be true when PE particles=false");
            } finally {
                effOut.release();
            }

            // 2. Add Speed II (id=1, amp=1) via 0.15 4-byte amplifier encoding, then CHANGE_DIMENSION re-emits it
            ByteBuf addSpeed = Unpooled.buffer();
            addSpeed.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.MOB_EFFECT));
            addSpeed.writeLong(10L);
            addSpeed.writeByte(1);
            addSpeed.writeByte(1); // SPEED
            addSpeed.writeInt(1);  // amplifier=1 (Speed II)
            addSpeed.writeByte(1); // particles=true
            addSpeed.writeInt(600);
            PacketBridgeHelper.pe(session, addSpeed);
            drainPacketIds(fakeJava);
            assertEquals(2, session.activeSelfEffects.size());

            ByteBuf chgDim = Unpooled.buffer();
            chgDim.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.CHANGE_DIMENSION));
            chgDim.writeByte(1);
            PacketBridgeHelper.pe(session, chgDim);
            List<Integer> dimIds = drainPacketIds(fakeJava);
            assertEquals(2, dimIds.stream().filter(id -> id == JavaPacketIds.PLAY_CB_ENTITY_EFFECT).count(),
                    "Active potion effects must be re-emitted after dimension change");

            // 3. Remove Speed (1)
            ByteBuf remSpeed = Unpooled.buffer();
            remSpeed.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.MOB_EFFECT));
            remSpeed.writeLong(10L);
            remSpeed.writeByte(3); // EVENT_REMOVE
            remSpeed.writeByte(1);
            PacketBridgeHelper.pe(session, remSpeed);

            ByteBuf remOut = fakeJava.readOutbound();
            assertNotNull(remOut);
            try {
                assertEquals(JavaPacketIds.PLAY_CB_REMOVE_ENTITY_EFFECT, JavaVarIntCodec.readVarInt(remOut));
                assertEquals(10, JavaVarIntCodec.readVarInt(remOut));
                assertEquals(1, remOut.readUnsignedByte());
            } finally {
                remOut.release();
            }
            assertFalse(session.activeSelfEffects.containsKey(1));
        } finally {
            session.closeAll("test end");
            fakeJava.finishAndReleaseAll();
        }
    }

    @Test
    void proxiesLiveServerMotdAndPlayerCountsViaRakNetPing() throws Exception {
        RakNetServerPinger.ServerStatus parsed = RakNetServerPinger.parseUnconnectedPongPayload(
                "MCPE;Test\\;Server MOTD;84;0.15.10;42;120;12345;Sub",
                "Fallback MOTD", 20);
        assertEquals("Test;Server MOTD", parsed.motd());
        assertEquals(42, parsed.onlinePlayers());
        assertEquals(120, parsed.maxPlayers());

        // Live UDP mock server + JavaServerHandler Status handshake
        AtomicBoolean stop = new AtomicBoolean(false);
        NioEventLoopGroup group = new NioEventLoopGroup(1);
        try (DatagramSocket udp = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"))) {
            int port = udp.getLocalPort();
            Thread serverThread = new Thread(() -> {
                byte[] buf = new byte[512];
                while (!stop.get()) {
                    try {
                        DatagramPacket req = new DatagramPacket(buf, buf.length);
                        udp.receive(req);
                        if (req.getLength() > 0 && (buf[0] & 0xFF) == RakNetConstants.ID_UNCONNECTED_PING) {
                            byte[] motdBytes = "MCPE;Live SkyWars Hub;84;0.15.10;17;100".getBytes(StandardCharsets.UTF_8);
                            ByteBuffer out = ByteBuffer.allocate(35 + motdBytes.length);
                            out.put((byte) RakNetConstants.ID_UNCONNECTED_PONG);
                            out.putLong(System.currentTimeMillis());
                            out.putLong(987654321L);
                            out.put(RakNetConstants.OFFLINE_MESSAGE_MAGIC);
                            out.putShort((short) motdBytes.length);
                            out.put(motdBytes);
                            byte[] raw = out.array();
                            udp.send(new DatagramPacket(raw, raw.length, req.getAddress(), req.getPort()));
                        }
                    } catch (Exception ignored) {
                    }
                }
            });
            serverThread.setDaemon(true);
            serverThread.start();

            ProxyConfig cfg = ProxyConfig.load(new String[]{
                    "--target-host", "127.0.0.1",
                    "--target-port", String.valueOf(port),
                    "--motd", "Fallback MOTD",
                    "--max-players", "20"
            });
            EmbeddedChannel javaCh = new EmbeddedChannel(
                    new JavaServerHandler(cfg, group, java.util.concurrent.ForkJoinPool.commonPool(),
                            BlockPaletteTranslator.createDefault(), RecipeRegistry.createDefault())
            );
            try {
                ByteBuf hs = Unpooled.buffer();
                JavaVarIntCodec.writeVarInt(hs, 0x00);
                JavaVarIntCodec.writeVarInt(hs, JavaPacketIds.PROTOCOL_VERSION);
                JavaVarIntCodec.writeString(hs, "127.0.0.1");
                hs.writeShort(25565);
                JavaVarIntCodec.writeVarInt(hs, 1); // STATUS
                javaCh.writeInbound(hs);

                ByteBuf statusReq = Unpooled.buffer();
                JavaVarIntCodec.writeVarInt(statusReq, 0x00);
                javaCh.writeInbound(statusReq);

                ByteBuf resp = null;
                long deadline = System.currentTimeMillis() + 2000L;
                while ((resp = javaCh.readOutbound()) == null && System.currentTimeMillis() < deadline) {
                    javaCh.runPendingTasks();
                    Thread.sleep(10);
                }
                assertNotNull(resp, "Expected Java status JSON response from proxied RakNet server");
                try {
                    assertEquals(0x00, JavaVarIntCodec.readVarInt(resp));
                    JsonObject json = JsonParser.parseString(JavaVarIntCodec.readString(resp, 32768)).getAsJsonObject();
                    assertEquals("Live SkyWars Hub", json.getAsJsonObject("description").get("text").getAsString());
                    assertEquals(17, json.getAsJsonObject("players").get("online").getAsInt());
                    assertEquals(100, json.getAsJsonObject("players").get("max").getAsInt());
                } finally {
                    resp.release();
                }
            } finally {
                javaCh.finishAndReleaseAll();
            }
        } finally {
            stop.set(true);
            group.shutdownGracefully().syncUninterruptibly();
        }
    }

    private static void sendPeAddEntity(BridgeSession session, long eid, int type) {
        ByteBuf pkt = Unpooled.buffer();
        pkt.writeByte(PePacketIds.wireId(session.peVersion, LogicalPacket.ADD_ENTITY));
        pkt.writeLong(eid);
        pkt.writeInt(type);
        for (int i = 0; i < 8; i++) {
            pkt.writeFloat(0f);
        }
        pkt.writeByte(0x7F);
        PacketBridgeHelper.pe(session, pkt);
    }

    private static void writePeString(ByteBuf buf, String s) {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        buf.writeShort(bytes.length);
        buf.writeBytes(bytes);
    }

    private static List<Integer> drainPacketIds(EmbeddedChannel channel) {
        List<Integer> ids = new ArrayList<>();
        ByteBuf pkt;
        while ((pkt = channel.readOutbound()) != null) {
            try {
                ids.add(JavaVarIntCodec.readVarInt(pkt));
            } finally {
                pkt.release();
            }
        }
        return ids;
    }

    private static final class PacketBridgeHelper {
        static void pe(BridgeSession s, ByteBuf buf) {
            try {
                com.mcpebridge.translator.PacketBridge.handlePePacket(s, buf);
            } finally {
                buf.release();
            }
        }

        static void java(BridgeSession s, ByteBuf buf) {
            try {
                com.mcpebridge.translator.PacketBridge.handleJavaPlayPacket(s, buf);
            } finally {
                buf.release();
            }
        }
    }
}
