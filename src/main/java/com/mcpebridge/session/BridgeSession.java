package com.mcpebridge.session;

import com.mcpebridge.chunk.ChunkTranslator;
import com.mcpebridge.config.ProxyConfig;
import com.mcpebridge.inventory.InventoryWindow;
import com.mcpebridge.inventory.ItemStack;
import com.mcpebridge.inventory.RecipeRegistry;
import com.mcpebridge.network.raknet.RakNetClient;
import com.mcpebridge.protocol.pe.PeProtocolVersion;
import com.mcpebridge.registry.BlockPaletteTranslator;
import com.mcpebridge.skin.SkinService;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.util.concurrent.ScheduledFuture;

import java.nio.charset.StandardCharsets;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Per-player session state binding a Java 1.8.8 Netty TCP Channel
 * to an upstream MCPE 0.14.3 RakNet UDP connection and multi-core worker pool.
 */
public final class BridgeSession {

    public record SpawnedPlayerState(
            long entityId,
            UUID uuid,
            double x,
            double y,
            double z,
            float yaw,
            float headYaw,
            float pitch,
            int heldJavaItemId,
            ItemStack heldItem,
            ItemStack helmet,
            ItemStack chestplate,
            ItemStack leggings,
            ItemStack boots
    ) {
        public SpawnedPlayerState(
                long entityId, UUID uuid, double x, double y, double z,
                float yaw, float pitch, int heldJavaItemId
        ) {
            this(entityId, uuid, x, y, z, yaw, yaw, pitch, heldJavaItemId,
                    ItemStack.EMPTY, ItemStack.EMPTY, ItemStack.EMPTY, ItemStack.EMPTY, ItemStack.EMPTY);
        }

        public SpawnedPlayerState withPos(double nx, double ny, double nz, float nyaw, float nheadYaw, float npitch) {
            return new SpawnedPlayerState(entityId, uuid, nx, ny, nz, nyaw, nheadYaw, npitch,
                    heldJavaItemId, heldItem, helmet, chestplate, leggings, boots);
        }

        public SpawnedPlayerState withHeld(ItemStack newHeld) {
            int itemId = (newHeld == null || newHeld.isEmpty()) ? 0 : newHeld.id();
            return new SpawnedPlayerState(entityId, uuid, x, y, z, yaw, headYaw, pitch,
                    itemId, newHeld == null ? ItemStack.EMPTY : newHeld,
                    helmet, chestplate, leggings, boots);
        }

        public SpawnedPlayerState withArmor(ItemStack h, ItemStack c, ItemStack l, ItemStack b) {
            return new SpawnedPlayerState(entityId, uuid, x, y, z, yaw, headYaw, pitch,
                    heldJavaItemId, heldItem,
                    h == null ? ItemStack.EMPTY : h,
                    c == null ? ItemStack.EMPTY : c,
                    l == null ? ItemStack.EMPTY : l,
                    b == null ? ItemStack.EMPTY : b);
        }
    }

    public record PendingBlockEntity(int x, int y, int z, Map<String, Object> tag) { }

    public record TrackedEntityState(
            long peEntityId,
            boolean isPlayer,
            UUID uuid,
            double x,
            double y,
            double z,
            float yaw,
            float pitch,
            boolean pureHologram,
            boolean invisible,
            String nametag,
            boolean showNametag,
            List<Integer> hologramArmorStandIds
    ) {
        public TrackedEntityState withPos(double nx, double ny, double nz, float nyaw, float npitch) {
            return new TrackedEntityState(peEntityId, isPlayer, uuid, nx, ny, nz, nyaw, npitch,
                    pureHologram, invisible, nametag, showNametag, hologramArmorStandIds);
        }

        public TrackedEntityState withMeta(boolean newInvisible, String newNametag, boolean newShowNametag, List<Integer> newIds) {
            return new TrackedEntityState(peEntityId, isPlayer, uuid, x, y, z, yaw, pitch,
                    pureHologram, newInvisible, newNametag, newShowNametag, newIds);
        }
    }

    public record QueuedMapPayload(
            short javaMapId,
            byte scale,
            int width,
            int height,
            int xOffset,
            int yOffset,
            byte[] colors,
            String contentDigest
    ) { }

    public record QueuedItemFrameUpdate(
            long posKey,
            int frameEid,
            int bx,
            int by,
            int bz,
            int javaFacing,
            boolean spawnNeeded,
            ItemStack frameItem,
            int rotation,
            long peMapId
    ) { }

    public record ActivePotionEffect(
            int effectId,
            int amplifier,
            int durationTicks,
            boolean particles
    ) { }

    public final Channel javaChannel;
    public final ProxyConfig config;
    public final ExecutorService computeExecutor;
    public final BlockPaletteTranslator blockTranslator;
    public final ChunkTranslator chunkTranslator;
    public final RecipeRegistry recipeRegistry;
    public final InventoryWindow inventoryWindow;

    public volatile RakNetClient rakNetClient;
    public volatile java.util.function.Consumer<ByteBuf> testPeOutboundSink = null;
    public volatile PeProtocolVersion peVersion;
    public volatile boolean autoNegotiateVersion;
    public volatile boolean fallbackAttempted = false;

    public volatile String username = "Player";
    public volatile UUID uuid = UUID.nameUUIDFromBytes("OfflinePlayer:Player".getBytes(StandardCharsets.UTF_8));
    public volatile long entityId = 1L;
    public volatile int gamemode = 0;
    public volatile int baseGamemode = 0;
    public volatile int adventureFlags = 0;
    public volatile boolean allowFlight = false;
    public volatile int dimension = 0;
    public volatile boolean sneaking = false;
    public volatile boolean sprinting = false;

    public volatile float health = 20.0f;
    public volatile float food = 20.0f;
    public volatile float saturation = 5.0f;
    public volatile int xpLevel = 0;
    public volatile float xpProgress = 0.0f;
    public volatile boolean awaitingRespawn = false;
    public volatile boolean clientRequestedRespawn = false;

    public volatile String peSkinId = "Standard_Custom";
    public volatile byte[] peSkinData = SkinService.createOpaqueSteveRgba();
    public volatile String mojangTextureValue = null;
    public volatile String mojangTextureSignature = null;

    // Keyed by effective Java UUID
    public final Map<UUID, String> playerListProfiles = new ConcurrentHashMap<>();
    public final Map<UUID, String> playerDisplayNames = new ConcurrentHashMap<>();
    public final Map<UUID, String> playerPeSkinIds = new ConcurrentHashMap<>();
    public final Map<UUID, byte[]> playerPeSkinData = new ConcurrentHashMap<>();
    public final Map<UUID, SkinService.SkinProfile> resolvedPlayerSkins = new ConcurrentHashMap<>();
    public final Map<UUID, String> lastSentPlayerTextureValue = new ConcurrentHashMap<>();
    public final Set<UUID> activePlayerListUuids = ConcurrentHashMap.newKeySet();
    public final Set<UUID> pendingPlayerListRemovals = ConcurrentHashMap.newKeySet();
    public final Set<UUID> realPlayerRawUuids = ConcurrentHashMap.newKeySet();
    public final Set<UUID> realPlayerJavaUuids = ConcurrentHashMap.newKeySet();
    public final Map<UUID, Integer> tabRemovalEpoch = new ConcurrentHashMap<>();
    public final Set<UUID> skinLookupInFlight = ConcurrentHashMap.newKeySet();
    public final Map<Integer, ActivePotionEffect> activeSelfEffects = new ConcurrentHashMap<>();

    // Keyed by raw server UUID (fallback lookup when PLAYER_LIST arrives without entityId or shared by NPCs)
    public final Map<UUID, String> rawPlayerPeSkinIds = new ConcurrentHashMap<>();
    public final Map<UUID, byte[]> rawPlayerPeSkinData = new ConcurrentHashMap<>();
    public final Map<UUID, String> rawPlayerDisplayNames = new ConcurrentHashMap<>();
    public final Map<UUID, Set<Long>> rawUuidToEntities = new ConcurrentHashMap<>();

    // Keyed by PE entityId -> prevents shared-UUID Slapper/NPC entities from overwriting each other
    public final Map<Long, UUID> entityToRawUuid = new ConcurrentHashMap<>();
    public final Map<Long, UUID> entityToJavaUuid = new ConcurrentHashMap<>();
    public final Map<UUID, Long> javaUuidOwnerEntityId = new ConcurrentHashMap<>();
    public final Map<Long, Integer> peToJavaEntityIds = new ConcurrentHashMap<>();
    public final Map<Integer, Long> javaToPeEntityIds = new ConcurrentHashMap<>();
    public final Map<Long, SpawnedPlayerState> spawnedRemotePlayers = new ConcurrentHashMap<>();
    public final Map<Long, TrackedEntityState> trackedEntities = new ConcurrentHashMap<>();

    public final Set<String> hiddenNameTeams = ConcurrentHashMap.newKeySet();
    public final Map<Long, Integer> itemFrameEntities = new ConcurrentHashMap<>();
    public final Map<Long, Integer> itemFrameFacings = new ConcurrentHashMap<>();
    public final Map<Long, Long> itemFramePeMapIds = new ConcurrentHashMap<>();
    public final Map<Long, QueuedItemFrameUpdate> spawnedItemFrameMetadata = new ConcurrentHashMap<>();
    public final Map<Long, List<PendingBlockEntity>> pendingBlockEntities = new ConcurrentHashMap<>();

    // Map ID translation, texture deduplication, and paced delivery queues
    public final Map<Long, Short> peToJavaMapIds = new ConcurrentHashMap<>();
    public final Map<Short, String> lastSentMapDigestByJavaId = new ConcurrentHashMap<>();
    public final Map<String, Short> fullTileDigestToCanonicalJavaId = new ConcurrentHashMap<>();
    public final Map<Long, String> peMapLastFullDigest = new ConcurrentHashMap<>();
    public final Set<Long> requestedPeMapIds = ConcurrentHashMap.newKeySet();

    public final Deque<Long> pendingMapRequestOrder = new ConcurrentLinkedDeque<>();
    public final Set<Long> pendingMapRequestSet = ConcurrentHashMap.newKeySet();
    public final Map<Short, QueuedMapPayload> pendingMapPayloads = new ConcurrentHashMap<>();
    public final Deque<Short> pendingMapPayloadOrder = new ConcurrentLinkedDeque<>();
    public final Map<Long, QueuedItemFrameUpdate> pendingItemFrameUpdates = new ConcurrentHashMap<>();
    public final Deque<Long> pendingItemFrameOrder = new ConcurrentLinkedDeque<>();
    public final Deque<UUID> pendingSkinRefreshOrder = new ConcurrentLinkedDeque<>();
    public final Set<UUID> pendingSkinRefreshSet = ConcurrentHashMap.newKeySet();

    public volatile long deliveryWindowStartMs = 0L;
    public volatile int windowMapsSent = 0;
    public volatile int windowMapRequestsSent = 0;
    public volatile int windowFramesSent = 0;
    public volatile int windowSkinRefreshesSent = 0;
    public volatile ScheduledFuture<?> deliveryFlushTask = null;

    public final Map<Long, byte[][]> chunkBlockIds = new ConcurrentHashMap<>();
    public final Map<Long, byte[][]> chunkBlockMetas = new ConcurrentHashMap<>();
    public final Map<Long, byte[]> cachedJavaChunkPackets = new ConcurrentHashMap<>();
    public volatile long worldGeneration = 0L;

    public volatile ScheduledFuture<?> pendingEatTask = null;
    public volatile ScheduledFuture<?> pendingPosLookTask = null;
    public volatile ScheduledFuture<?> pendingRespawnFallbackTask = null;
    public volatile boolean pendingInitialPosLook = false;
    public volatile int spawnChunkX = 0;
    public volatile int spawnChunkZ = 0;
    public volatile int chunksDelivered = 0;
    private int syntheticWindowSeq = 101;
    private final AtomicInteger remappedEntitySeq = new AtomicInteger(1_899_999_999);
    private final AtomicInteger syntheticEntitySeq = new AtomicInteger(2_000_000_000);
    private final AtomicInteger mapIdSeq = new AtomicInteger(1);

    public volatile double x = 0.0;
    public volatile double y = 64.0;
    public volatile double z = 0.0;
    public volatile float yaw = 0.0f;
    public volatile float pitch = 0.0f;
    public volatile boolean onGround = true;
    public volatile boolean spawned = false;
    public volatile boolean enforcePreSpawnOrdering = false;
    public volatile Boolean moveEntityUsesEyeOffset = null;
    public final Deque<ByteBuf> preSpawnPePackets = new ConcurrentLinkedDeque<>();

    public BridgeSession(
            Channel javaChannel,
            ProxyConfig config,
            BlockPaletteTranslator blockTranslator,
            RecipeRegistry recipeRegistry
    ) {
        this(javaChannel, config, java.util.concurrent.ForkJoinPool.commonPool(), blockTranslator, recipeRegistry);
    }

    public BridgeSession(
            Channel javaChannel,
            ProxyConfig config,
            ExecutorService computeExecutor,
            BlockPaletteTranslator blockTranslator,
            RecipeRegistry recipeRegistry
    ) {
        this.javaChannel = javaChannel;
        this.config = config;
        this.computeExecutor = computeExecutor;
        this.blockTranslator = blockTranslator;
        this.chunkTranslator = new ChunkTranslator(blockTranslator);
        this.recipeRegistry = recipeRegistry;
        this.inventoryWindow = new InventoryWindow(recipeRegistry);
        this.peVersion = config.initialPeVersion();
        this.autoNegotiateVersion = config.isAutoNegotiateVersion();
    }

    public void applySkinProfile(SkinService.SkinProfile profile) {
        if (profile == null) {
            return;
        }
        this.peSkinId = profile.peSkinId();
        this.peSkinData = profile.peSkinData();
        this.mojangTextureValue = profile.mojangTextureValue();
        this.mojangTextureSignature = profile.mojangTextureSignature();
    }

    /**
     * Resolves a unique non-colliding Java UUID per live PE player/NPC entity.
     * PocketMine NPC/Slapper plugins frequently reuse UUID(0,0) or identical UUIDs across NPCs,
     * which causes Java 1.8.8 client playerInfoMap collisions and invisible/missing entities.
     */
    public UUID resolveOrAliasJavaUuid(long eid, UUID rawUuid) {
        UUID safeRaw = rawUuid != null ? rawUuid : new UUID(0L, 0L);
        if (eid != 0L) {
            UUID prevRaw = entityToRawUuid.get(eid);
            if (prevRaw != null && !prevRaw.equals(safeRaw)) {
                unbindEntityUuidMapping(eid);
            }
            UUID existing = entityToJavaUuid.get(eid);
            if (existing != null) {
                return existing;
            }
        }
        boolean isZeroUuid = safeRaw.getMostSignificantBits() == 0L && safeRaw.getLeastSignificantBits() == 0L;
        UUID candidate = safeRaw;
        if (!isZeroUuid && !safeRaw.equals(this.uuid) && eid != 0L) {
            Long prevOwner = javaUuidOwnerEntityId.putIfAbsent(safeRaw, eid);
            if (prevOwner == null || prevOwner == eid) {
                bindEntityUuidMapping(eid, safeRaw, safeRaw);
                return safeRaw;
            }
        } else if (eid == 0L && !isZeroUuid) {
            return safeRaw;
        }
        candidate = UUID.nameUUIDFromBytes(("pe-entity-alias:" + eid + ":" + safeRaw).getBytes(StandardCharsets.UTF_8));
        if (eid != 0L) {
            javaUuidOwnerEntityId.put(candidate, eid);
            bindEntityUuidMapping(eid, safeRaw, candidate);
        }
        return candidate;
    }

    private void bindEntityUuidMapping(long eid, UUID rawUuid, UUID javaUuid) {
        entityToRawUuid.put(eid, rawUuid);
        entityToJavaUuid.put(eid, javaUuid);
        rawUuidToEntities.computeIfAbsent(rawUuid, k -> ConcurrentHashMap.newKeySet()).add(eid);
    }

    public UUID unbindEntityUuidMapping(long eid) {
        UUID rawUuid = entityToRawUuid.remove(eid);
        if (rawUuid != null) {
            Set<Long> set = rawUuidToEntities.get(rawUuid);
            if (set != null) {
                set.remove(eid);
                if (set.isEmpty()) {
                    rawUuidToEntities.remove(rawUuid, set);
                }
            }
        }
        UUID javaUuid = entityToJavaUuid.remove(eid);
        if (javaUuid != null) {
            javaUuidOwnerEntityId.remove(javaUuid, eid);
        }
        return javaUuid;
    }

    public int resolveJavaEntityId(long peEid) {
        Integer existing = peToJavaEntityIds.get(peEid);
        if (existing != null) {
            return existing;
        }
        if (peEid > 0L && peEid < 1_800_000_000L) {
            int direct = (int) peEid;
            Long owner = javaToPeEntityIds.putIfAbsent(direct, peEid);
            if (owner == null || owner == peEid) {
                peToJavaEntityIds.put(peEid, direct);
                return direct;
            }
        }
        while (true) {
            int candidate = remappedEntitySeq.getAndDecrement();
            if (candidate <= 1_000_000_000) {
                remappedEntitySeq.set(1_899_999_999);
            }
            if (javaToPeEntityIds.putIfAbsent(candidate, peEid) == null) {
                peToJavaEntityIds.put(peEid, candidate);
                return candidate;
            }
        }
    }

    public long resolvePeEntityId(int javaEid) {
        return javaToPeEntityIds.getOrDefault(javaEid, (long) javaEid);
    }

    public void unbindJavaEntityId(long peEid) {
        Integer javaEid = peToJavaEntityIds.remove(peEid);
        if (javaEid != null) {
            javaToPeEntityIds.remove(javaEid, peEid);
        }
    }

    public int bumpTabRemovalEpoch(UUID javaUuid) {
        return tabRemovalEpoch.merge(javaUuid, 1, Integer::sum);
    }

    public int currentTabRemovalEpoch(UUID javaUuid) {
        return tabRemovalEpoch.getOrDefault(javaUuid, 0);
    }

    public synchronized int nextSyntheticWindowId() {
        int id = syntheticWindowSeq++;
        if (syntheticWindowSeq > 125) {
            syntheticWindowSeq = 101;
        }
        return id;
    }

    public int nextSyntheticEntityId() {
        return syntheticEntitySeq.getAndDecrement();
    }

    public short resolveJavaMapId(long peMapId) {
        return peToJavaMapIds.computeIfAbsent(peMapId, id -> allocateFreshJavaMapId(id));
    }

    public short allocateDedicatedJavaMapId(long peMapId) {
        short fresh = allocateFreshJavaMapId(peMapId);
        peToJavaMapIds.put(peMapId, fresh);
        return fresh;
    }

    private short allocateFreshJavaMapId(long preferredPeId) {
        if (preferredPeId >= 0 && preferredPeId <= 32767 && !peToJavaMapIds.containsValue((short) preferredPeId)) {
            return (short) preferredPeId;
        }
        int candidate = mapIdSeq.getAndIncrement();
        while (peToJavaMapIds.containsValue((short) (candidate & 0x7FFF))) {
            candidate = mapIdSeq.getAndIncrement();
        }
        return (short) (candidate & 0x7FFF);
    }

    public static long blockPosKey(int x, int y, int z) {
        return (((long) x & 0x3FFFFFFL) << 38) | (((long) y & 0xFFFL) << 26) | ((long) z & 0x3FFFFFFL);
    }

    public void cacheChunkBlocks(int chunkX, int chunkZ, byte[][] sectionIds) {
        cacheChunkBlocks(chunkX, chunkZ, sectionIds, null);
    }

    public void cacheChunkBlocks(int chunkX, int chunkZ, byte[][] sectionIds, byte[][] sectionMetas) {
        if (sectionIds == null) {
            return;
        }
        if (chunkBlockIds.size() > 512) {
            chunkBlockIds.clear();
            chunkBlockMetas.clear();
            cachedJavaChunkPackets.clear();
        }
        long key = chunkKey(chunkX, chunkZ);
        chunkBlockIds.put(key, sectionIds);
        if (sectionMetas != null) {
            chunkBlockMetas.put(key, sectionMetas);
        }
    }

    public void evictCachedChunk(int chunkX, int chunkZ) {
        long key = chunkKey(chunkX, chunkZ);
        chunkBlockIds.remove(key);
        chunkBlockMetas.remove(key);
        cachedJavaChunkPackets.remove(key);
    }

    public void cacheJavaChunkPacket(int chunkX, int chunkZ, byte[] packetBytes) {
        if (packetBytes == null || packetBytes.length == 0) {
            return;
        }
        if (cachedJavaChunkPackets.size() > 512) {
            cachedJavaChunkPackets.clear();
        }
        cachedJavaChunkPackets.put(chunkKey(chunkX, chunkZ), packetBytes);
    }

    public void updateCachedBlock(int x, int y, int z, int peBlockId) {
        updateCachedBlock(x, y, z, peBlockId, -1);
    }

    public void updateCachedBlock(int x, int y, int z, int peBlockId, int peMeta) {
        if (y < 0 || y >= 128) {
            return;
        }
        long key = chunkKey(Math.floorDiv(x, 16), Math.floorDiv(z, 16));
        byte[][] sections = chunkBlockIds.get(key);
        if (sections == null) {
            return;
        }
        int sy = y >>> 4;
        if (sections[sy] == null) {
            sections[sy] = new byte[4096];
        }
        int idx = ((y & 0x0F) << 8) | ((z & 0x0F) << 4) | (x & 0x0F);
        sections[sy][idx] = (byte) (peBlockId & 0xFF);
        if (peMeta >= 0) {
            byte[][] metas = chunkBlockMetas.get(key);
            if (metas != null) {
                if (metas[sy] == null) {
                    metas[sy] = new byte[2048];
                }
                int nibIdx = idx >>> 1;
                int shift = (idx & 1) << 2;
                metas[sy][nibIdx] = (byte) ((metas[sy][nibIdx] & ~(0x0F << shift)) | ((peMeta & 0x0F) << shift));
            }
        }
    }

    public int getCachedPeBlockId(int x, int y, int z) {
        if (y < 0 || y >= 128) {
            return 0;
        }
        byte[][] sections = chunkBlockIds.get(chunkKey(Math.floorDiv(x, 16), Math.floorDiv(z, 16)));
        if (sections == null) {
            return 0;
        }
        int sy = y >>> 4;
        if (sections[sy] == null) {
            return 0;
        }
        int idx = ((y & 0x0F) << 8) | ((z & 0x0F) << 4) | (x & 0x0F);
        return sections[sy][idx] & 0xFF;
    }

    public int getCachedPeBlockMeta(int x, int y, int z) {
        if (y < 0 || y >= 128) {
            return 0;
        }
        byte[][] metas = chunkBlockMetas.get(chunkKey(Math.floorDiv(x, 16), Math.floorDiv(z, 16)));
        if (metas == null) {
            return 0;
        }
        int sy = y >>> 4;
        if (metas[sy] == null) {
            return 0;
        }
        int idx = ((y & 0x0F) << 8) | ((z & 0x0F) << 4) | (x & 0x0F);
        int b = metas[sy][idx >>> 1] & 0xFF;
        return ((idx & 1) == 0) ? (b & 0x0F) : ((b >>> 4) & 0x0F);
    }

    public boolean isChunkCached(int chunkX, int chunkZ) {
        return chunkBlockIds.containsKey(chunkKey(chunkX, chunkZ));
    }

    public void queuePendingBlockEntity(int bx, int by, int bz, Map<String, Object> tag) {
        long cKey = chunkKey(Math.floorDiv(bx, 16), Math.floorDiv(bz, 16));
        pendingBlockEntities.computeIfAbsent(cKey, k -> new java.util.concurrent.CopyOnWriteArrayList<>())
                .add(new PendingBlockEntity(bx, by, bz, tag));
    }

    public List<PendingBlockEntity> drainPendingBlockEntities(int chunkX, int chunkZ) {
        List<PendingBlockEntity> list = pendingBlockEntities.remove(chunkKey(chunkX, chunkZ));
        return list == null ? List.of() : list;
    }

    public static long chunkKey(int cx, int cz) {
        return (((long) cx) << 32) ^ (cz & 0xFFFFFFFFL);
    }

    public void cancelPendingEat() {
        ScheduledFuture<?> task = this.pendingEatTask;
        if (task != null) {
            task.cancel(false);
            this.pendingEatTask = null;
        }
    }

    public void cancelPendingPosLook() {
        ScheduledFuture<?> task = this.pendingPosLookTask;
        if (task != null) {
            task.cancel(false);
            this.pendingPosLookTask = null;
        }
    }

    public void cancelPendingRespawnFallback() {
        ScheduledFuture<?> task = this.pendingRespawnFallbackTask;
        if (task != null) {
            task.cancel(false);
            this.pendingRespawnFallbackTask = null;
        }
    }

    public void cancelDeliveryFlushTask() {
        ScheduledFuture<?> task = this.deliveryFlushTask;
        if (task != null) {
            task.cancel(false);
            this.deliveryFlushTask = null;
        }
    }

    public void resetWorldState(boolean clearCachedChunks) {
        this.worldGeneration++;
        cancelPendingEat();
        cancelPendingPosLook();
        cancelDeliveryFlushTask();
        if (clearCachedChunks) {
            chunkBlockIds.clear();
            chunkBlockMetas.clear();
            cachedJavaChunkPackets.clear();
        }
        pendingBlockEntities.clear();
        trackedEntities.clear();
        spawnedRemotePlayers.clear();
        entityToRawUuid.clear();
        entityToJavaUuid.clear();
        javaUuidOwnerEntityId.clear();
        rawUuidToEntities.clear();
        peToJavaEntityIds.clear();
        javaToPeEntityIds.clear();
        hiddenNameTeams.clear();
        itemFrameEntities.clear();
        itemFrameFacings.clear();
        itemFramePeMapIds.clear();
        spawnedItemFrameMetadata.clear();
        pendingItemFrameUpdates.clear();
        pendingItemFrameOrder.clear();
        requestedPeMapIds.clear();
        pendingMapRequestSet.clear();
        pendingMapRequestOrder.clear();
        lastSentMapDigestByJavaId.clear();
        peMapLastFullDigest.clear();
        fullTileDigestToCanonicalJavaId.clear();
        pendingMapPayloads.clear();
        pendingMapPayloadOrder.clear();
        skinLookupInFlight.clear();
        pendingSkinRefreshOrder.clear();
        pendingSkinRefreshSet.clear();
        pendingPlayerListRemovals.clear();
        if (this.entityId != 0L) {
            resolveJavaEntityId(this.entityId);
        }
    }

    public void sendToJava(ByteBuf packet) {
        if (javaChannel.isActive()) {
            javaChannel.writeAndFlush(packet);
        } else {
            packet.release();
        }
    }

    public void sendToPe(ByteBuf packet, boolean immediate) {
        java.util.function.Consumer<ByteBuf> sink = this.testPeOutboundSink;
        if (sink != null) {
            sink.accept(packet);
            return;
        }
        RakNetClient client = this.rakNetClient;
        if (client != null && client.isConnected()) {
            client.sendGamePacket(packet, immediate);
        } else {
            packet.release();
        }
    }

    public void closeAll(String reason) {
        cancelPendingEat();
        cancelPendingPosLook();
        cancelPendingRespawnFallback();
        cancelDeliveryFlushTask();
        ByteBuf buffered;
        while ((buffered = preSpawnPePackets.pollFirst()) != null) {
            buffered.release();
        }
        RakNetClient client = this.rakNetClient;
        if (client != null) {
            client.close(reason);
        }
        if (javaChannel.isActive()) {
            javaChannel.close();
        }
    }
}
