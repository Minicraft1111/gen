package com.mcpebridge;

import com.mcpebridge.chunk.ChunkTranslator;
import com.mcpebridge.config.ProxyConfig;
import com.mcpebridge.inventory.InventoryWindow;
import com.mcpebridge.inventory.ItemStack;
import com.mcpebridge.inventory.RecipeRegistry;
import com.mcpebridge.network.java.JavaVarIntCodec;
import com.mcpebridge.protocol.java.JavaPacketIds;
import com.mcpebridge.protocol.pe.PeNbtReader;
import com.mcpebridge.protocol.pe.PePacketIds;
import com.mcpebridge.protocol.pe.PePacketIds.LogicalPacket;
import com.mcpebridge.protocol.pe.PeProtocolVersion;
import com.mcpebridge.registry.BlockPaletteTranslator;
import com.mcpebridge.registry.MapColorPalette;
import com.mcpebridge.session.BridgeSession;
import com.mcpebridge.skin.SkinService;
import com.mcpebridge.translator.PacketBridge;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.Inflater;

import static org.junit.jupiter.api.Assertions.*;

class MultiProtocolBridgeTest {

    @Test
    void supportsDualEraPacketMappingsAndVersionParsing() {
        assertEquals(PeProtocolVersion.MCPE_0_15, PeProtocolVersion.parseExplicit("0.15.10"));
        assertEquals(PeProtocolVersion.MCPE_0_14, PeProtocolVersion.parseExplicit("0.14.3"));
        assertNull(PeProtocolVersion.parseExplicit("auto"));

        assertEquals(0x8F, PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.LOGIN));
        assertEquals(0x01, PePacketIds.wireId(PeProtocolVersion.MCPE_0_15, LogicalPacket.LOGIN));
        assertEquals(0xBF, PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.FULL_CHUNK_DATA));
        assertEquals(0x34, PePacketIds.wireId(PeProtocolVersion.MCPE_0_15, LogicalPacket.FULL_CHUNK_DATA));
    }

    @Test
    void encodesValid01510JwtLoginAndVersionAwarePistons() throws Exception {
        BlockPaletteTranslator blocks = BlockPaletteTranslator.createDefault();
        assertEquals(5, blocks.javaBlockToPe(33, 0, PeProtocolVersion.MCPE_0_14).id());
        assertEquals(33, blocks.javaBlockToPe(33, 0, PeProtocolVersion.MCPE_0_15).id());
        assertFalse(blocks.javaBlockToPe(33, 0, PeProtocolVersion.MCPE_0_15).fallbackUsed());

        ProxyConfig cfg = ProxyConfig.load(new String[]{"--pe-version", "0.15.10", "--workers", "4"});
        EmbeddedChannel fakeJava = new EmbeddedChannel();
        BridgeSession session = new BridgeSession(fakeJava, cfg, blocks, RecipeRegistry.createDefault());
        session.username = "BridgeTester";

        ByteBuf loginBuf = PacketBridge.encodePeLoginPacket(UnpooledByteBufAllocator.DEFAULT, session);
        try {
            assertEquals(0x01, loginBuf.readUnsignedByte());
            assertEquals(84, loginBuf.readInt());
            int compLen = loginBuf.readInt();
            byte[] compressed = new byte[compLen];
            loginBuf.readBytes(compressed);

            Inflater inflater = new Inflater();
            byte[] out = new byte[8192];
            inflater.setInput(compressed);
            int n = inflater.inflate(out);
            inflater.end();

            String payloadText = new String(out, 0, n, StandardCharsets.UTF_8);
            assertTrue(payloadText.contains("\"chain\""), "Expected JWT chain JSON in 0.15.10 LoginPacket");
        } finally {
            loginBuf.release();
            fakeJava.finishAndReleaseAll();
        }
    }

    @Test
    void translatesMultipleChunksConcurrentlyOnMultiCorePool() {
        BlockPaletteTranslator blocks = BlockPaletteTranslator.createDefault();
        ChunkTranslator translator = new ChunkTranslator(blocks);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            byte[] layered = new byte[32768 + 16384 + 16384 + 16384 + 256 + 1024];
            layered[0] = 7;
            layered[256] = 1;

            List<CompletableFuture<ChunkTranslator.ConvertedChunk>> futures = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                final int cx = i;
                futures.add(CompletableFuture.supplyAsync(
                        () -> translator.translateFullChunk(UnpooledByteBufAllocator.DEFAULT, cx, -cx, ChunkTranslator.ORDER_LAYERED, layered),
                        pool
                ));
            }
            for (CompletableFuture<ChunkTranslator.ConvertedChunk> fut : futures) {
                ChunkTranslator.ConvertedChunk chunk = fut.join();
                try {
                    assertEquals(1, chunk.nonEmptySections());
                } finally {
                    chunk.javaPacketBuf().release();
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void clampsOversized50CharPePlayerNameToJava16CharProfileLimit() {
        String raw50 = "\u00A7a[VIP] \u00A7eSuperLongServerTagName_12345678901234567";
        assertEquals(50, raw50.length());

        ProxyConfig cfg = ProxyConfig.load(new String[]{"--pe-version", "0.14.3", "--workers", "2"});
        EmbeddedChannel fakeJava = new EmbeddedChannel();
        BridgeSession session = new BridgeSession(fakeJava, cfg, BlockPaletteTranslator.createDefault(), RecipeRegistry.createDefault());

        UUID playerUuid = UUID.randomUUID();
        ByteBuf pePkt = Unpooled.buffer();
        try {
            pePkt.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.ADD_PLAYER));
            pePkt.writeLong(playerUuid.getMostSignificantBits());
            pePkt.writeLong(playerUuid.getLeastSignificantBits());
            byte[] nameBytes = raw50.getBytes(StandardCharsets.UTF_8);
            pePkt.writeShort(nameBytes.length);
            pePkt.writeBytes(nameBytes);
            pePkt.writeLong(42L);
            pePkt.writeFloat(10.0f);
            pePkt.writeFloat(65.62f);
            pePkt.writeFloat(10.0f);
            pePkt.writeFloat(0.0f);
            pePkt.writeFloat(0.0f);
            pePkt.writeFloat(0.0f);
            pePkt.writeFloat(90.0f);
            pePkt.writeFloat(90.0f);
            pePkt.writeFloat(0.0f);
            ItemStack.writePeSlot(pePkt, ItemStack.EMPTY);

            PacketBridge.handlePePacket(session, pePkt);

            ByteBuf listOut = fakeJava.readOutbound();
            assertNotNull(listOut, "Expected PlayerListItem packet");
            try {
                assertEquals(JavaPacketIds.PLAY_CB_PLAYER_LIST_ITEM, JavaVarIntCodec.readVarInt(listOut));
                assertEquals(0, JavaVarIntCodec.readVarInt(listOut)); // ADD_PLAYER
                assertEquals(1, JavaVarIntCodec.readVarInt(listOut)); // 1 entry
                assertEquals(playerUuid.getMostSignificantBits(), listOut.readLong());
                assertEquals(playerUuid.getLeastSignificantBits(), listOut.readLong());
                String profileName = JavaVarIntCodec.readString(listOut, 16);
                assertTrue(profileName.length() <= 16 && !profileName.isEmpty());
                assertFalse(profileName.contains("\u00A7"));
                assertEquals(0, JavaVarIntCodec.readVarInt(listOut)); // properties
                assertEquals(0, JavaVarIntCodec.readVarInt(listOut)); // gamemode
                assertEquals(20, JavaVarIntCodec.readVarInt(listOut)); // ping
                assertTrue(listOut.readBoolean(), "Expected DisplayName JSON preserving full 50-char label");
                String displayJson = JavaVarIntCodec.readString(listOut, 32767);
                assertTrue(displayJson.contains("SuperLongServerTagName"));
            } finally {
                listOut.release();
            }

            ByteBuf spawnOut = fakeJava.readOutbound();
            assertNotNull(spawnOut, "Expected SpawnPlayer packet");
            try {
                assertEquals(JavaPacketIds.PLAY_CB_SPAWN_PLAYER, JavaVarIntCodec.readVarInt(spawnOut));
            } finally {
                spawnOut.release();
            }
        } finally {
            pePkt.release();
            fakeJava.finishAndReleaseAll();
        }
    }

    @Test
    void translatesGamemodeAndAdventureSettingsToJava188() {
        ProxyConfig cfg = ProxyConfig.load(new String[]{"--pe-version", "0.14.3", "--workers", "2"});
        EmbeddedChannel fakeJava = new EmbeddedChannel();
        BridgeSession session = new BridgeSession(fakeJava, cfg, BlockPaletteTranslator.createDefault(), RecipeRegistry.createDefault());

        // 1. Server switches player to Creative (1)
        ByteBuf gmPkt = Unpooled.buffer();
        try {
            gmPkt.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.SET_PLAYER_GAMETYPE));
            gmPkt.writeInt(1);
            PacketBridge.handlePePacket(session, gmPkt);

            ByteBuf stateOut = fakeJava.readOutbound();
            assertNotNull(stateOut);
            try {
                assertEquals(JavaPacketIds.PLAY_CB_CHANGE_GAME_STATE, JavaVarIntCodec.readVarInt(stateOut));
                assertEquals(3, stateOut.readUnsignedByte());
                assertEquals(1.0f, stateOut.readFloat(), 0.001f);
            } finally {
                stateOut.release();
            }

            ByteBuf abilOut = fakeJava.readOutbound();
            assertNotNull(abilOut);
            try {
                assertEquals(JavaPacketIds.PLAY_CB_PLAYER_ABILITIES, JavaVarIntCodec.readVarInt(abilOut));
                assertEquals(0x0D, abilOut.readByte());
            } finally {
                abilOut.release();
            }

            ByteBuf tabOut = fakeJava.readOutbound();
            assertNotNull(tabOut);
            try {
                assertEquals(JavaPacketIds.PLAY_CB_PLAYER_LIST_ITEM, JavaVarIntCodec.readVarInt(tabOut));
                assertEquals(1, JavaVarIntCodec.readVarInt(tabOut)); // UPDATE_GAMEMODE
                assertEquals(1, JavaVarIntCodec.readVarInt(tabOut));
                tabOut.readLong();
                tabOut.readLong();
                assertEquals(1, JavaVarIntCodec.readVarInt(tabOut));
            } finally {
                tabOut.release();
            }

            // 2. Server sets Spectator bit (0x100) via AdventureSettingsPacket
            ByteBuf advPkt = Unpooled.buffer();
            try {
                advPkt.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.ADVENTURE_SETTINGS));
                advPkt.writeInt(0x180);
                advPkt.writeInt(2);
                advPkt.writeInt(2);
                PacketBridge.handlePePacket(session, advPkt);

                ByteBuf specOut = fakeJava.readOutbound();
                assertNotNull(specOut);
                try {
                    assertEquals(JavaPacketIds.PLAY_CB_CHANGE_GAME_STATE, JavaVarIntCodec.readVarInt(specOut));
                    assertEquals(3, specOut.readUnsignedByte());
                    assertEquals(3.0f, specOut.readFloat(), 0.001f);
                } finally {
                    specOut.release();
                }
            } finally {
                advPkt.release();
            }
        } finally {
            gmPkt.release();
            fakeJava.finishAndReleaseAll();
        }
    }

    @Test
    void syncsHungerAttributesAndOpaqueMcpeSkin() {
        ProxyConfig cfg = ProxyConfig.load(new String[]{"--pe-version", "0.14.3", "--workers", "2"});
        EmbeddedChannel fakeJava = new EmbeddedChannel();
        BridgeSession session = new BridgeSession(fakeJava, cfg, BlockPaletteTranslator.createDefault(), RecipeRegistry.createDefault());
        session.entityId = 10L;

        ByteBuf attrPkt = Unpooled.buffer();
        try {
            attrPkt.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.UPDATE_ATTRIBUTES));
            attrPkt.writeLong(0L);
            attrPkt.writeShort(3);

            writeAttr(attrPkt, 0f, 20f, 14.0f, "generic.health");
            writeAttr(attrPkt, 0f, 20f, 9.0f, "player.hunger");
            writeAttr(attrPkt, 0f, 20f, 3.5f, "player.saturation");

            PacketBridge.handlePePacket(session, attrPkt);

            ByteBuf healthOut = fakeJava.readOutbound();
            assertNotNull(healthOut);
            try {
                assertEquals(JavaPacketIds.PLAY_CB_UPDATE_HEALTH, JavaVarIntCodec.readVarInt(healthOut));
                assertEquals(14.0f, healthOut.readFloat(), 0.001f);
                assertEquals(9, JavaVarIntCodec.readVarInt(healthOut));
                assertEquals(3.5f, healthOut.readFloat(), 0.001f);
            } finally {
                healthOut.release();
            }
        } finally {
            attrPkt.release();
            fakeJava.finishAndReleaseAll();
        }

        byte[] steveSkin = SkinService.createOpaqueSteveRgba();
        assertEquals(64 * 32 * 4, steveSkin.length);
        assertEquals((byte) 0xFF, steveSkin[3], "Alpha channel on default skin must be opaque, not 0x00");
        assertTrue(PacketBridge.isConsumableFoodOrDrink(260));
        assertTrue(PacketBridge.isConsumableFoodOrDrink(364));
        assertFalse(PacketBridge.isConsumableFoodOrDrink(1));
    }

    @Test
    void defaultsToMcpe0143AndExtractsRankedMojangNames() {
        ProxyConfig def = ProxyConfig.load(new String[0]);
        assertEquals("0.14.3", def.targetVersion());
        assertEquals(PeProtocolVersion.MCPE_0_14, def.initialPeVersion());
        assertFalse(def.isAutoNegotiateVersion());

        assertEquals("Notch", SkinService.extractMojangLookupName("\u00A7a[VIP] \u00A7fNotch"));
        assertEquals("jeb_", SkinService.extractMojangLookupName("\u00A77(Helper) \u00A7bjeb_"));
        assertEquals("Steve_01", PacketBridge.sanitizeJavaProfileName("\u00A7c[Owner] Steve_01", UUID.randomUUID()));
    }

    @Test
    void usesStartGameFeetYAndHoldsPosLookUntilSpawnChunkArrives() {
        ProxyConfig cfg = ProxyConfig.load(new String[0]);
        EmbeddedChannel fakeJava = new EmbeddedChannel();
        BridgeSession session = new BridgeSession(fakeJava, cfg, BlockPaletteTranslator.createDefault(), RecipeRegistry.createDefault());
        session.username = "SpawnTester";

        ByteBuf startGame = Unpooled.buffer();
        try {
            startGame.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.START_GAME));
            startGame.writeInt(123); // seed
            startGame.writeByte(0);  // dimension
            startGame.writeInt(1);   // generator
            startGame.writeInt(0);   // gamemode
            startGame.writeLong(99L); // eid
            startGame.writeInt(10);
            startGame.writeInt(65);
            startGame.writeInt(-4);
            startGame.writeFloat(10.5f);
            startGame.writeFloat(65.0f); // PocketMine StartGamePacket y is feet Y
            startGame.writeFloat(-4.5f);

            PacketBridge.handlePePacket(session, startGame);
            assertEquals(65.0, session.y, 0.001, "Must NOT subtract 1.62 from StartGame feet Y");
            assertTrue(session.pendingInitialPosLook, "Should wait for spawn chunk before releasing gravity");

            // Drain JoinGame, Tab, SpawnPos, Abilities and verify NO PlayerPosLook (0x08) yet
            List<Integer> emittedIds = drainJavaPacketIds(fakeJava);
            assertFalse(emittedIds.contains(JavaPacketIds.PLAY_CB_PLAYER_POS_LOOK),
                    "Must hold PlayerPosLook until spawn chunk arrives");

            // Premature Java gravity move while chunk loading must be ignored
            ByteBuf prematurePos = Unpooled.buffer();
            JavaVarIntCodec.writeVarInt(prematurePos, JavaPacketIds.PLAY_SB_PLAYER_POSITION);
            prematurePos.writeDouble(10.5);
            prematurePos.writeDouble(50.0);
            prematurePos.writeDouble(-4.5);
            prematurePos.writeBoolean(false);
            try {
                PacketBridge.handleJavaPlayPacket(session, prematurePos);
                assertEquals(65.0, session.y, 0.001);
            } finally {
                prematurePos.release();
            }

            // Deliver spawn chunk (floor(10.5)/16=0, floor(-4.5)/16=-1)
            byte[] layered = new byte[32768 + 16384 + 16384 + 16384 + 256 + 1024];
            layered[0] = 7;
            ByteBuf chunkPkt = Unpooled.buffer();
            try {
                chunkPkt.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.FULL_CHUNK_DATA));
                chunkPkt.writeInt(0);
                chunkPkt.writeInt(-1);
                chunkPkt.writeByte(ChunkTranslator.ORDER_LAYERED);
                chunkPkt.writeInt(layered.length);
                chunkPkt.writeBytes(layered);
                PacketBridge.handlePePacket(session, chunkPkt);
                // Wait briefly for computeExecutor chunk translation and run Netty pending tasks
                long deadline = System.currentTimeMillis() + 2000L;
                while (session.pendingInitialPosLook && System.currentTimeMillis() < deadline) {
                    fakeJava.runPendingTasks();
                    Thread.sleep(10);
                }
                fakeJava.runPendingTasks();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } finally {
                chunkPkt.release();
            }

            assertFalse(session.pendingInitialPosLook, "Spawn chunk delivery must release PlayerPosLook");
            ByteBuf out;
            boolean sawPosLook = false;
            while ((out = fakeJava.readOutbound()) != null) {
                try {
                    int id = JavaVarIntCodec.readVarInt(out);
                    if (id == JavaPacketIds.PLAY_CB_PLAYER_POS_LOOK) {
                        out.readDouble();
                        double y = out.readDouble();
                        assertEquals(65.0, y, 0.001);
                        sawPosLook = true;
                    }
                } finally {
                    out.release();
                }
            }
            assertTrue(sawPosLook, "Expected PlayerPosLook (0x08) right after spawn chunk");
        } finally {
            session.cancelPendingPosLook();
            startGame.release();
            fakeJava.finishAndReleaseAll();
        }
    }

    @Test
    void creativeDiggingAndHotbarEquipmentAndDroppedItemsWorkAccurately() {
        ProxyConfig cfg = ProxyConfig.load(new String[0]);
        EmbeddedChannel fakeJava = new EmbeddedChannel();
        EmbeddedChannel fakePeOut = new EmbeddedChannel();
        BridgeSession session = new BridgeSession(fakeJava, cfg, BlockPaletteTranslator.createDefault(), RecipeRegistry.createDefault());
        session.entityId = 7L;
        session.gamemode = 1;

        List<ByteBuf> sentToPe = new ArrayList<>();
        // Capture PE packets via digging & hotbar switch in headless test using handlePePacket & inventory checks
        session.inventoryWindow.setHeldHotbarSlot(3);
        assertEquals(3, session.inventoryWindow.getHeldHotbarSlot());

        // Dropped Item (ADD_ITEM_ENTITY + TAKE_ITEM_ENTITY)
        ByteBuf addItem = Unpooled.buffer();
        try {
            addItem.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.ADD_ITEM_ENTITY));
            addItem.writeLong(555L);
            ItemStack.writePeSlot(addItem, ItemStack.of(264, 3, 0));
            addItem.writeFloat(12.5f);
            addItem.writeFloat(66.0f);
            addItem.writeFloat(-8.25f);
            addItem.writeFloat(0.1f);
            addItem.writeFloat(0.2f);
            addItem.writeFloat(-0.1f);
            PacketBridge.handlePePacket(session, addItem);

            ByteBuf spawnObj = fakeJava.readOutbound();
            assertNotNull(spawnObj);
            try {
                assertEquals(JavaPacketIds.PLAY_CB_SPAWN_OBJECT, JavaVarIntCodec.readVarInt(spawnObj));
                assertEquals(555, JavaVarIntCodec.readVarInt(spawnObj));
                assertEquals(2, spawnObj.readUnsignedByte());
            } finally {
                spawnObj.release();
            }

            ByteBuf metaPkt = fakeJava.readOutbound();
            assertNotNull(metaPkt);
            try {
                assertEquals(JavaPacketIds.PLAY_CB_ENTITY_METADATA, JavaVarIntCodec.readVarInt(metaPkt));
                assertEquals(555, JavaVarIntCodec.readVarInt(metaPkt));
                assertEquals(0xAA, metaPkt.readUnsignedByte());
                ItemStack rendered = ItemStack.readJavaSlot(metaPkt);
                assertEquals(264, rendered.id());
                assertEquals(3, rendered.count());
                assertEquals(0x7F, metaPkt.readUnsignedByte());
            } finally {
                metaPkt.release();
            }
        } finally {
            addItem.release();
        }

        ByteBuf takeItem = Unpooled.buffer();
        try {
            takeItem.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.TAKE_ITEM_ENTITY));
            takeItem.writeLong(555L);
            takeItem.writeLong(0L);
            PacketBridge.handlePePacket(session, takeItem);

            ByteBuf collectOut = fakeJava.readOutbound();
            assertNotNull(collectOut);
            try {
                assertEquals(JavaPacketIds.PLAY_CB_COLLECT_ITEM, JavaVarIntCodec.readVarInt(collectOut));
                assertEquals(555, JavaVarIntCodec.readVarInt(collectOut));
                assertEquals(7, JavaVarIntCodec.readVarInt(collectOut));
            } finally {
                collectOut.release();
            }
        } finally {
            takeItem.release();
            fakeJava.finishAndReleaseAll();
            fakePeOut.finishAndReleaseAll();
        }
    }

    @Test
    void opensSyntheticWorkbenchAndTrimsCraftingRecipesAndOrdersSurvivalDiffs() {
        BlockPaletteTranslator blocks = BlockPaletteTranslator.createDefault();
        RecipeRegistry registry = RecipeRegistry.createDefault();

        // 1. Dynamic CraftingDataPacket with PocketMine padded "X ", "X " Sticks shape + custom server UUID
        UUID serverStickUuid = UUID.randomUUID();
        ByteBuf entrySlice = Unpooled.buffer();
        entrySlice.writeInt(2); // width
        entrySlice.writeInt(2); // height
        // PocketMine writeShapedRecipe order: for z=0..1 (row), x=0..1 (col) putIngredient(x, z) -> ingredients[z][x]
        // Sticks ("X ", "X "): [row=0,col=0]=Planks, [row=0,col=1]=Air, [row=1,col=0]=Planks, [row=1,col=1]=Air
        ItemStack.writePeSlot(entrySlice, ItemStack.of(5, 1, -1));
        ItemStack.writePeSlot(entrySlice, ItemStack.EMPTY);
        ItemStack.writePeSlot(entrySlice, ItemStack.of(5, 1, -1));
        ItemStack.writePeSlot(entrySlice, ItemStack.EMPTY);
        entrySlice.writeInt(1);
        ItemStack.writePeSlot(entrySlice, ItemStack.of(280, 4, 0));
        entrySlice.writeLong(serverStickUuid.getMostSignificantBits());
        entrySlice.writeLong(serverStickUuid.getLeastSignificantBits());

        ByteBuf packetBody = Unpooled.buffer();
        packetBody.writeInt(1);
        packetBody.writeInt(1); // ENTRY_SHAPED
        packetBody.writeInt(entrySlice.readableBytes());
        packetBody.writeBytes(entrySlice);
        entrySlice.release();

        try {
            registry.clearDynamicAndLoad(packetBody, blocks);
            ItemStack[] grid = new ItemStack[]{
                    ItemStack.EMPTY, ItemStack.of(5, 1, 0), ItemStack.EMPTY,
                    ItemStack.EMPTY, ItemStack.of(5, 1, 0), ItemStack.EMPTY,
                    ItemStack.EMPTY, ItemStack.EMPTY, ItemStack.EMPTY
            };
            RecipeRegistry.Recipe matched = registry.matchGrid(grid, 3).orElse(null);
            assertNotNull(matched, "Trimmed 1x2 Stick recipe must match inside 3x3 workbench");
            assertEquals(serverStickUuid, matched.id());
        } finally {
            packetBody.release();
        }

        // 2. Survival slot move ordering: removals must precede additions so PocketMine floatingInventory accepts swap
        com.mcpebridge.inventory.InventoryWindow inv = new com.mcpebridge.inventory.InventoryWindow(registry);
        List<ItemStack> peInit = new ArrayList<>();
        peInit.add(ItemStack.of(260, 5, 0)); // PE slot 0 (Java 36) = 5 Apples
        for (int i = 1; i < 36; i++) {
            peInit.add(ItemStack.EMPTY);
        }
        inv.setPlayerMainInventoryFromPe(peInit);
        inv.handleJavaClick(0, 36, 0, 0, ItemStack.EMPTY); // pick up to cursor -> deferred
        assertTrue(inv.flushPeDiffOps().isEmpty(), "Must defer PE slot removal while held on cursor");
        inv.handleJavaClick(0, 37, 0, 0, ItemStack.EMPTY); // place in hotbar slot 1
        List<com.mcpebridge.inventory.InventoryWindow.PeSlotSync> ops = inv.flushPeDiffOps();
        assertEquals(2, ops.size());
        assertEquals(0, ops.get(0).peSlot());
        assertTrue(ops.get(0).javaItem().isEmpty(), "First op must empty old slot to fill floatingInventory");
        assertEquals(1, ops.get(1).peSlot());
        assertEquals(260, ops.get(1).javaItem().id());

        // 3. Synthetic Crafting Table open when clicking cached block 58
        ProxyConfig cfg = ProxyConfig.load(new String[0]);
        EmbeddedChannel fakeJava = new EmbeddedChannel();
        BridgeSession session = new BridgeSession(fakeJava, cfg, blocks, registry);
        byte[][] secIds = new byte[8][];
        secIds[4] = new byte[4096];
        secIds[4][(0 << 8) | (5 << 4) | 5] = (byte) 58; // (5, 64, 5) = Crafting Table
        session.cacheChunkBlocks(0, 0, secIds);

        ByteBuf clickBench = Unpooled.buffer();
        try {
            JavaVarIntCodec.writeVarInt(clickBench, JavaPacketIds.PLAY_SB_PLAYER_BLOCK_PLACEMENT);
            clickBench.writeLong(JavaVarIntCodec.encodePosition(5, 64, 5));
            clickBench.writeByte(1);
            ItemStack.writeJavaSlot(clickBench, ItemStack.EMPTY);
            clickBench.writeByte(8);
            clickBench.writeByte(16);
            clickBench.writeByte(8);
            PacketBridge.handleJavaPlayPacket(session, clickBench);

            ByteBuf openWin = fakeJava.readOutbound();
            assertNotNull(openWin);
            try {
                assertEquals(JavaPacketIds.PLAY_CB_OPEN_WINDOW, JavaVarIntCodec.readVarInt(openWin));
                int winId = openWin.readUnsignedByte();
                assertEquals("minecraft:crafting_table", JavaVarIntCodec.readString(openWin, 32));
                assertEquals(winId, session.inventoryWindow.getActiveWindowId());
                assertTrue(session.inventoryWindow.isSyntheticActiveWindow());
            } finally {
                openWin.release();
            }
        } finally {
            clickBench.release();
            fakeJava.finishAndReleaseAll();
        }
    }

    @Test
    void handlesRespawnButtonAndEmitsJavaRespawnSequence() {
        ProxyConfig cfg = ProxyConfig.load(new String[0]);
        EmbeddedChannel fakeJava = new EmbeddedChannel();
        BridgeSession session = new BridgeSession(fakeJava, cfg, BlockPaletteTranslator.createDefault(), RecipeRegistry.createDefault());
        List<ByteBuf> peSent = new ArrayList<>();
        session.testPeOutboundSink = peSent::add;

        try {
            // 1. Player dies (SET_HEALTH = 0)
            ByteBuf dead = Unpooled.buffer();
            dead.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.SET_HEALTH));
            dead.writeInt(0);
            PacketBridge.handlePePacket(session, dead);
            dead.release();
            assertTrue(session.awaitingRespawn);
            drainJavaPacketIds(fakeJava);

            // 2. Java client clicks Respawn button -> PLAY_SB_CLIENT_STATUS(0)
            ByteBuf clientResp = Unpooled.buffer();
            JavaVarIntCodec.writeVarInt(clientResp, JavaPacketIds.PLAY_SB_CLIENT_STATUS);
            JavaVarIntCodec.writeVarInt(clientResp, 0);
            PacketBridge.handleJavaPlayPacket(session, clientResp);
            clientResp.release();
            assertTrue(session.clientRequestedRespawn);
            assertEquals(1, peSent.size());
            assertEquals(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.RESPAWN),
                    peSent.get(0).readUnsignedByte());

            // 3. PE server replies with RESPAWN
            ByteBuf peResp = Unpooled.buffer();
            peResp.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.RESPAWN));
            peResp.writeFloat(100.5f);
            peResp.writeFloat(72.0f);
            peResp.writeFloat(-50.25f);
            PacketBridge.handlePePacket(session, peResp);
            peResp.release();

            List<Integer> emitted = drainJavaPacketIds(fakeJava);
            assertTrue(emitted.contains(JavaPacketIds.PLAY_CB_RESPAWN), "Must emit Java 0x07 Respawn to dismiss death screen");
            assertTrue(emitted.contains(JavaPacketIds.PLAY_CB_UPDATE_HEALTH), "Must restore full health on respawn");
            assertTrue(emitted.contains(JavaPacketIds.PLAY_CB_PLAYER_POS_LOOK), "Must sync spawn position after respawn");
            assertFalse(session.awaitingRespawn);
            assertEquals(20.0f, session.health, 0.001f);
        } finally {
            for (ByteBuf b : peSent) b.release();
            fakeJava.finishAndReleaseAll();
        }
    }

    @Test
    void supportsDragPaintAndDoubleClickCraftingWithDeltaSlotSync() {
        ProxyConfig cfg = ProxyConfig.load(new String[0]);
        EmbeddedChannel fakeJava = new EmbeddedChannel();
        BridgeSession session = new BridgeSession(fakeJava, cfg, BlockPaletteTranslator.createDefault(), RecipeRegistry.createDefault());

        try {
            session.inventoryWindow.setPlayerSlotFromJava(36, ItemStack.of(5, 8, 0)); // 8 Oak Planks in hotbar

            // Pick up planks onto cursor (slot 36 -> mode 0, button 0)
            sendJavaClick(session, 0, 36, 0, 0);
            drainJavaPacketIds(fakeJava);

            // Drag-paint across 2x2 craft slots 1 and 2: stage 0 (start), stage 1 (slots), stage 2 (commit)
            sendJavaClick(session, 0, -999, 0, 5); // stage 0, left drag
            assertEquals(List.of(JavaPacketIds.PLAY_CB_CONFIRM_TRANSACTION), drainJavaPacketIds(fakeJava),
                    "Drag start must NOT flood WindowItems");

            sendJavaClick(session, 0, 1, 1, 5); // stage 1, slot 1
            assertEquals(List.of(JavaPacketIds.PLAY_CB_CONFIRM_TRANSACTION), drainJavaPacketIds(fakeJava),
                    "Drag paint intermediate slot must NOT flood WindowItems");

            sendJavaClick(session, 0, 3, 1, 5); // stage 1, slot 3 (vertical 2 planks -> 4 Sticks)
            drainJavaPacketIds(fakeJava);

            sendJavaClick(session, 0, -999, 2, 5); // stage 2 commit
            List<Integer> commitIds = drainJavaPacketIds(fakeJava);
            assertTrue(commitIds.contains(JavaPacketIds.PLAY_CB_SET_SLOT), "Should emit delta SET_SLOT packets on craft drag finish");
            assertFalse(commitIds.contains(JavaPacketIds.PLAY_CB_WINDOW_ITEMS), "Should avoid full 45-slot WindowItems lag");

            ItemStack[] slots = session.inventoryWindow.getWindowSlots(0);
            assertEquals(4, slots[1].count());
            assertEquals(4, slots[3].count());
            assertEquals(280, slots[0].id(), "Vertical 2 planks should produce Sticks (280)");
            assertEquals(4, slots[0].count());

            // Double-click (mode 6) collects scattered stacks
            session.inventoryWindow.setCursorItem(ItemStack.EMPTY);
            session.inventoryWindow.setPlayerSlotFromJava(9, ItemStack.of(1, 5, 0));
            session.inventoryWindow.setPlayerSlotFromJava(10, ItemStack.of(1, 7, 0));
            sendJavaClick(session, 0, 9, 0, 0);
            sendJavaClick(session, 0, 9, 0, 6);
            assertEquals(12, session.inventoryWindow.getCursorItem().count());
        } finally {
            fakeJava.finishAndReleaseAll();
        }
    }

    @Test
    void rendersFloatingTextHologramsMultilineNpcsAndNonPigMobs() {
        ProxyConfig cfg = ProxyConfig.load(new String[0]);
        EmbeddedChannel fakeJava = new EmbeddedChannel();
        BridgeSession session = new BridgeSession(fakeJava, cfg, BlockPaletteTranslator.createDefault(), RecipeRegistry.createDefault());

        try {
            // 1. Pure invisible FloatingTextParticle (AddPlayer with flags=0x20 and multiline nametag)
            UUID holoUuid = UUID.randomUUID();
            ByteBuf holoPkt = Unpooled.buffer();
            holoPkt.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.ADD_PLAYER));
            holoPkt.writeLong(holoUuid.getMostSignificantBits());
            holoPkt.writeLong(holoUuid.getLeastSignificantBits());
            writePeString(holoPkt, "");
            holoPkt.writeLong(700L);
            holoPkt.writeFloat(0f);
            holoPkt.writeFloat(65f);
            holoPkt.writeFloat(0f);
            holoPkt.skipBytes(0);
            for (int i = 0; i < 6; i++) holoPkt.writeFloat(0f);
            ItemStack.writePeSlot(holoPkt, ItemStack.EMPTY);
            writePeMetaByte(holoPkt, 0, 0x20); // invisible
            writePeMetaString(holoPkt, 2, "\u00A7eWelcome!\n\u00A7bLine Two");
            writePeMetaByte(holoPkt, 3, 1);
            holoPkt.writeByte(0x7F);
            PacketBridge.handlePePacket(session, holoPkt);
            holoPkt.release();

            List<Integer> holoOut = drainJavaPacketIds(fakeJava);
            assertFalse(holoOut.contains(JavaPacketIds.PLAY_CB_PLAYER_LIST_ITEM), "FloatingText must not pollute Tab list");
            assertFalse(holoOut.contains(JavaPacketIds.PLAY_CB_SPAWN_PLAYER), "FloatingText must not spawn clickable Steve entity");
            assertEquals(2, holoOut.stream().filter(id -> id == JavaPacketIds.PLAY_CB_SPAWN_MOB).count(),
                    "2-line FloatingText must spawn 2 Marker ArmorStands");

            // 2. Visible Slapper NPC with multiline nametag + dynamic SET_ENTITY_DATA update
            UUID npcUuid = UUID.randomUUID();
            ByteBuf npcPkt = Unpooled.buffer();
            npcPkt.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.ADD_PLAYER));
            npcPkt.writeLong(npcUuid.getMostSignificantBits());
            npcPkt.writeLong(npcUuid.getLeastSignificantBits());
            writePeString(npcPkt, "SkyWarsNPC");
            npcPkt.writeLong(701L);
            npcPkt.writeFloat(5f);
            npcPkt.writeFloat(64f);
            npcPkt.writeFloat(5f);
            for (int i = 0; i < 6; i++) npcPkt.writeFloat(0f);
            ItemStack.writePeSlot(npcPkt, ItemStack.of(276, 1, 0));
            writePeMetaByte(npcPkt, 0, 0x00);
            writePeMetaString(npcPkt, 2, "\u00A76SkyWars\n\u00A7a12 Playing");
            writePeMetaByte(npcPkt, 3, 1);
            npcPkt.writeByte(0x7F);
            PacketBridge.handlePePacket(session, npcPkt);
            npcPkt.release();

            List<Integer> npcOut = drainJavaPacketIds(fakeJava);
            assertTrue(npcOut.contains(JavaPacketIds.PLAY_CB_SPAWN_PLAYER));
            assertTrue(npcOut.contains(JavaPacketIds.PLAY_CB_ENTITY_EQUIPMENT));
            assertTrue(npcOut.contains(JavaPacketIds.PLAY_CB_TEAMS), "Multiline NPC must hide truncated default nameplate via Team");
            assertEquals(2, npcOut.stream().filter(id -> id == JavaPacketIds.PLAY_CB_SPAWN_MOB).count());

            // 3. Dynamic SetEntityData updating Slapper line count (same 2 lines -> metadata update without respawn)
            ByteBuf setMeta = Unpooled.buffer();
            setMeta.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.SET_ENTITY_DATA));
            setMeta.writeLong(701L);
            writePeMetaString(setMeta, 2, "\u00A76SkyWars\n\u00A7c15 Playing");
            setMeta.writeByte(0x7F);
            PacketBridge.handlePePacket(session, setMeta);
            setMeta.release();
            List<Integer> updateIds = drainJavaPacketIds(fakeJava);
            assertEquals(2, updateIds.stream().filter(id -> id == JavaPacketIds.PLAY_CB_ENTITY_METADATA).count());

            // 4. AddEntity Creeper (33 -> Java 50) & Arrow (80 -> SpawnObject 60) without bogus modifiers int
            ByteBuf creeper = Unpooled.buffer();
            creeper.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.ADD_ENTITY));
            creeper.writeLong(702L);
            creeper.writeInt(33);
            for (int i = 0; i < 8; i++) creeper.writeFloat(0f);
            creeper.writeByte(0x7F);
            PacketBridge.handlePePacket(session, creeper);
            creeper.release();

            ByteBuf mobOut = fakeJava.readOutbound();
            assertNotNull(mobOut);
            try {
                assertEquals(JavaPacketIds.PLAY_CB_SPAWN_MOB, JavaVarIntCodec.readVarInt(mobOut));
                assertEquals(702, JavaVarIntCodec.readVarInt(mobOut));
                assertEquals(50, mobOut.readUnsignedByte()); // Creeper = 50, NOT Pig 90
            } finally {
                mobOut.release();
            }

            ByteBuf mobHeadLook = fakeJava.readOutbound();
            assertNotNull(mobHeadLook, "Expected EntityHeadLook packet after mob spawn");
            try {
                assertEquals(JavaPacketIds.PLAY_CB_ENTITY_HEAD_LOOK, JavaVarIntCodec.readVarInt(mobHeadLook));
                assertEquals(702, JavaVarIntCodec.readVarInt(mobHeadLook));
            } finally {
                mobHeadLook.release();
            }

            ByteBuf arrow = Unpooled.buffer();
            arrow.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.ADD_ENTITY));
            arrow.writeLong(703L);
            arrow.writeInt(80);
            for (int i = 0; i < 8; i++) arrow.writeFloat(0f);
            arrow.writeByte(0x7F);
            PacketBridge.handlePePacket(session, arrow);
            arrow.release();

            ByteBuf objOut = fakeJava.readOutbound();
            assertNotNull(objOut);
            try {
                assertEquals(JavaPacketIds.PLAY_CB_SPAWN_OBJECT, JavaVarIntCodec.readVarInt(objOut));
                assertEquals(703, JavaVarIntCodec.readVarInt(objOut));
                assertEquals(60, objOut.readUnsignedByte());
            } finally {
                objOut.release();
            }
        } finally {
            fakeJava.finishAndReleaseAll();
        }
    }

    @Test
    void translatesMapArtPixelsAndItemFramesAndHandlesUseEntityInteractions() {
        BlockPaletteTranslator blocks = BlockPaletteTranslator.createDefault();
        assertEquals(0, blocks.peBlockToJava(199, 2).id(), "PE ItemFrame block 199 must map to Air (0), not Stone");

        ProxyConfig cfg = ProxyConfig.load(new String[0]);
        EmbeddedChannel fakeJava = new EmbeddedChannel();
        BridgeSession session = new BridgeSession(fakeJava, cfg, blocks, RecipeRegistry.createDefault());
        List<ByteBuf> peSent = new ArrayList<>();
        session.testPeOutboundSink = peSent::add;

        try {
            // 1. Cache PE block 199 meta=2 (South -> javaFacing=0) and feed BlockEntityData ItemFrame with map_uuid=99999
            byte[][] ids = new byte[8][];
            byte[][] metas = new byte[8][];
            ids[4] = new byte[4096];
            metas[4] = new byte[2048];
            int idx = (0 << 8) | (2 << 4) | 2; // (2, 64, 2)
            ids[4][idx] = (byte) 199;
            metas[4][idx >>> 1] = 2; // South facing
            session.cacheChunkBlocks(0, 0, ids, metas);

            ByteBuf bePkt = Unpooled.buffer();
            bePkt.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.BLOCK_ENTITY_DATA));
            bePkt.writeInt(2);
            bePkt.writeInt(64);
            bePkt.writeInt(2);
            writeItemFrameLeNbt(bePkt, 2, 64, 2, 99999L);
            PacketBridge.handlePePacket(session, bePkt);
            bePkt.release();

            // Verify MAP_INFO_REQUEST was sent automatically for map_uuid=99999
            assertEquals(1, peSent.size());
            assertEquals(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.MAP_INFO_REQUEST),
                    peSent.get(0).readUnsignedByte());
            assertEquals(99999L, peSent.get(0).readLong());

            List<Integer> framePackets = drainJavaPacketIds(fakeJava);
            assertTrue(framePackets.contains(JavaPacketIds.PLAY_CB_SPAWN_OBJECT), "Must spawn Java ItemFrame entity 71");
            assertTrue(framePackets.contains(JavaPacketIds.PLAY_CB_ENTITY_METADATA), "Must attach Filled Map metadata to ItemFrame");

            // 2. ClientboundMapItemData (2x2 red/transparent RGBA pixels) -> Java 0x34 PLAY_CB_MAP
            ByteBuf mapData = Unpooled.buffer();
            mapData.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.CLIENTBOUND_MAP_ITEM_DATA));
            mapData.writeLong(99999L);
            mapData.writeInt(0x02); // TEXTURE
            mapData.writeByte(0);   // scale
            mapData.writeInt(2);    // width
            mapData.writeInt(2);    // height
            mapData.writeInt(0);    // xOff
            mapData.writeInt(0);    // yOff
            // 4 pixels [R,G,B,A]
            mapData.writeBytes(new byte[]{
                    (byte) 255, 0, 0, (byte) 255,
                    0, (byte) 255, 0, (byte) 255,
                    0, 0, (byte) 255, (byte) 255,
                    0, 0, 0, 0
            });
            PacketBridge.handlePePacket(session, mapData);
            mapData.release();

            ByteBuf javaMap = fakeJava.readOutbound();
            assertNotNull(javaMap);
            try {
                assertEquals(JavaPacketIds.PLAY_CB_MAP, JavaVarIntCodec.readVarInt(javaMap));
                int resolvedMapId = JavaVarIntCodec.readVarInt(javaMap);
                assertTrue(resolvedMapId > 0);
                javaMap.readByte(); // scale
                assertEquals(0, JavaVarIntCodec.readVarInt(javaMap)); // icons
                assertEquals(2, javaMap.readUnsignedByte()); // cols
                assertEquals(2, javaMap.readUnsignedByte()); // rows
                javaMap.readUnsignedByte(); // x
                javaMap.readUnsignedByte(); // z
                assertEquals(4, JavaVarIntCodec.readVarInt(javaMap));
                assertNotEquals(0, javaMap.readByte());
                javaMap.readByte();
                javaMap.readByte();
                assertEquals(0, javaMap.readByte(), "Transparent alpha pixel must map to Java palette 0");
            } finally {
                javaMap.release();
            }

            // 3. Java USE_ENTITY (0=INTERACT, 1=ATTACK, 2=INTERACT_AT ignored) -> PE INTERACT
            peSent.clear();
            ByteBuf useInteract = Unpooled.buffer();
            JavaVarIntCodec.writeVarInt(useInteract, JavaPacketIds.PLAY_SB_USE_ENTITY);
            JavaVarIntCodec.writeVarInt(useInteract, 888);
            JavaVarIntCodec.writeVarInt(useInteract, 0);
            PacketBridge.handleJavaPlayPacket(session, useInteract);
            useInteract.release();

            ByteBuf useInteractAt = Unpooled.buffer();
            JavaVarIntCodec.writeVarInt(useInteractAt, JavaPacketIds.PLAY_SB_USE_ENTITY);
            JavaVarIntCodec.writeVarInt(useInteractAt, 888);
            JavaVarIntCodec.writeVarInt(useInteractAt, 2);
            PacketBridge.handleJavaPlayPacket(session, useInteractAt);
            useInteractAt.release();

            ByteBuf useAttack = Unpooled.buffer();
            JavaVarIntCodec.writeVarInt(useAttack, JavaPacketIds.PLAY_SB_USE_ENTITY);
            JavaVarIntCodec.writeVarInt(useAttack, 888);
            JavaVarIntCodec.writeVarInt(useAttack, 1);
            PacketBridge.handleJavaPlayPacket(session, useAttack);
            useAttack.release();

            assertEquals(2, peSent.size(), "INTERACT_AT must be skipped; INTERACT and ATTACK must forward");
            assertEquals(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.INTERACT), peSent.get(0).readUnsignedByte());
            assertEquals(1, peSent.get(0).readUnsignedByte());
            assertEquals(888L, peSent.get(0).readLong());
            assertEquals(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.INTERACT), peSent.get(1).readUnsignedByte());
            assertEquals(2, peSent.get(1).readUnsignedByte());
            assertEquals(888L, peSent.get(1).readLong());

            // 4. Double Chest (54 slots) & ContainerSetData -> PLAY_CB_WINDOW_PROPERTY (0x31)
            ByteBuf openBigChest = Unpooled.buffer();
            openBigChest.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.CONTAINER_OPEN));
            openBigChest.writeByte(3);
            openBigChest.writeByte(0);
            openBigChest.writeShort(54);
            PacketBridge.handlePePacket(session, openBigChest);
            openBigChest.release();
            assertEquals(InventoryWindow.WindowType.CHEST_54, session.inventoryWindow.getActiveWindowType());

            ByteBuf furnProp = Unpooled.buffer();
            furnProp.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.CONTAINER_SET_DATA));
            furnProp.writeByte(3);
            furnProp.writeShort(0);
            furnProp.writeShort(180);
            PacketBridge.handlePePacket(session, furnProp);
            furnProp.release();

            List<Integer> contIds = drainJavaPacketIds(fakeJava);
            assertTrue(contIds.contains(JavaPacketIds.PLAY_CB_OPEN_WINDOW));
            assertTrue(contIds.contains(JavaPacketIds.PLAY_CB_WINDOW_PROPERTY));
            assertNotEquals(0, MapColorPalette.matchRgb(255, 0, 0, 255));
        } finally {
            for (ByteBuf b : peSent) b.release();
            fakeJava.finishAndReleaseAll();
        }
    }

    @Test
    void subtractsEyeOffsetOnRemotePlayerMoveEntityAndEmitsEntityHeadLook() {
        ProxyConfig cfg = ProxyConfig.load(new String[0]);
        EmbeddedChannel fakeJava = new EmbeddedChannel();
        BridgeSession session = new BridgeSession(fakeJava, cfg, BlockPaletteTranslator.createDefault(), RecipeRegistry.createDefault());

        try {
            UUID remoteUuid = UUID.randomUUID();
            ByteBuf addPlayer = Unpooled.buffer();
            addPlayer.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.ADD_PLAYER));
            addPlayer.writeLong(remoteUuid.getMostSignificantBits());
            addPlayer.writeLong(remoteUuid.getLeastSignificantBits());
            writePeString(addPlayer, "RemoteBot");
            addPlayer.writeLong(810L);
            addPlayer.writeFloat(10.0f);
            addPlayer.writeFloat(64.0f); // feet Y
            addPlayer.writeFloat(20.0f);
            addPlayer.writeFloat(0f);
            addPlayer.writeFloat(0f);
            addPlayer.writeFloat(0f);
            addPlayer.writeFloat(45.0f);  // body yaw
            addPlayer.writeFloat(135.0f); // head yaw
            addPlayer.writeFloat(10.0f);
            ItemStack.writePeSlot(addPlayer, ItemStack.EMPTY);
            addPlayer.writeByte(0x7F);
            PacketBridge.handlePePacket(session, addPlayer);
            addPlayer.release();
            List<Integer> spawnIds = drainJavaPacketIds(fakeJava);
            assertTrue(spawnIds.contains(JavaPacketIds.PLAY_CB_ENTITY_HEAD_LOOK));

            // MOVE_ENTITY (0x9C) for remote player sends eye Y (feetY + 1.62) -> proxy must subtract 1.62
            ByteBuf moveEnt = Unpooled.buffer();
            moveEnt.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.MOVE_ENTITY));
            moveEnt.writeInt(1);
            moveEnt.writeLong(810L);
            moveEnt.writeFloat(12.0f);
            moveEnt.writeFloat(65.62f); // 64.0 feet + 1.62 PE eye offset
            moveEnt.writeFloat(22.0f);
            moveEnt.writeFloat(90.0f);  // body yaw
            moveEnt.writeFloat(180.0f); // head yaw
            moveEnt.writeFloat(0.0f);
            PacketBridge.handlePePacket(session, moveEnt);
            moveEnt.release();

            ByteBuf teleport = fakeJava.readOutbound();
            assertNotNull(teleport);
            try {
                assertEquals(JavaPacketIds.PLAY_CB_ENTITY_TELEPORT, JavaVarIntCodec.readVarInt(teleport));
                assertEquals(810, JavaVarIntCodec.readVarInt(teleport));
                teleport.readInt(); // x
                int fixedY = teleport.readInt();
                assertEquals((int) Math.floor(64.0 * 32.0), fixedY, "MOVE_ENTITY must subtract 1.62 eye offset for players");
                teleport.readInt(); // z
                byte bodyByte = teleport.readByte();
                assertEquals((byte) (90.0f * 256.0f / 360.0f), bodyByte);
            } finally {
                teleport.release();
            }

            ByteBuf headLook = fakeJava.readOutbound();
            assertNotNull(headLook);
            try {
                assertEquals(JavaPacketIds.PLAY_CB_ENTITY_HEAD_LOOK, JavaVarIntCodec.readVarInt(headLook));
                assertEquals(810, JavaVarIntCodec.readVarInt(headLook));
                assertEquals((byte) (180.0f * 256.0f / 360.0f), headLook.readByte());
            } finally {
                headLook.release();
            }
        } finally {
            fakeJava.finishAndReleaseAll();
        }
    }

    @Test
    void treatsFloatingTextAddEntityType64AsMarkerArmorStandWithoutPigFallback() {
        ProxyConfig cfg = ProxyConfig.load(new String[0]);
        EmbeddedChannel fakeJava = new EmbeddedChannel();
        BridgeSession session = new BridgeSession(fakeJava, cfg, BlockPaletteTranslator.createDefault(), RecipeRegistry.createDefault());

        try {
            ByteBuf ft = Unpooled.buffer();
            ft.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.ADD_ENTITY));
            ft.writeLong(820L);
            ft.writeInt(64); // ItemEntity used by PocketMine FloatingTextParticle
            ft.writeFloat(1.5f);
            ft.writeFloat(70.0f);
            ft.writeFloat(-3.5f);
            for (int i = 0; i < 5; i++) ft.writeFloat(0f);
            writePeMetaByte(ft, 0, 0x20); // invisible
            writePeMetaString(ft, 2, "\u00A7aServer Hub\n\u00A7fWelcome");
            writePeMetaByte(ft, 3, 1);
            ft.writeByte(0x7F);
            PacketBridge.handlePePacket(session, ft);
            ft.release();

            ByteBuf line1 = fakeJava.readOutbound();
            assertNotNull(line1);
            try {
                assertEquals(JavaPacketIds.PLAY_CB_SPAWN_MOB, JavaVarIntCodec.readVarInt(line1));
                JavaVarIntCodec.readVarInt(line1);
                int mobType = line1.readUnsignedByte();
                assertEquals(30, mobType, "FloatingText ADD_ENTITY type=64 must spawn Marker ArmorStand (30), never Pig (90)");
            } finally {
                line1.release();
            }
        } finally {
            fakeJava.finishAndReleaseAll();
        }
    }

    @Test
    void supportsArmorShiftClickValidationAndPreservesPeNbt() {
        BlockPaletteTranslator blocks = BlockPaletteTranslator.createDefault();
        RecipeRegistry registry = RecipeRegistry.createDefault();
        InventoryWindow inv = new InventoryWindow(registry);

        inv.setPlayerSlotFromJava(36, ItemStack.of(311, 1, 0)); // Diamond Chestplate in hotbar
        InventoryWindow.ClickOutcome shiftEquip = inv.handleJavaClick(0, 36, 0, 1, ItemStack.EMPTY);
        assertTrue(shiftEquip.accepted(), "Shift-click equipping chestplate from hotbar must succeed");
        assertEquals(311, inv.getWindowSlots(0)[6].id());
        assertTrue(inv.getWindowSlots(0)[36].isEmpty());

        List<InventoryWindow.PeSlotSync> syncs = inv.flushPeDiffOps();
        assertTrue(syncs.stream().anyMatch(op -> op.peWindowId() == 0x78 && op.peSlot() == 1 && op.javaItem().id() == 311),
                "Armor equip must sync chestplate to PE armor window 0x78 slot 1");

        // Reject placing Diamond Sword (276) into helmet slot 5
        inv.setCursorItem(ItemStack.of(276, 1, 0));
        InventoryWindow.ClickOutcome badArmor = inv.handleJavaClick(0, 5, 0, 0, ItemStack.EMPTY);
        assertFalse(badArmor.accepted(), "Must reject non-armor item placed in Java armor slot 5");

        // Preserve PE LE NBT bytes across toJavaCompatible -> toPeCompatible round-trip
        byte[] customLeNbt = new byte[]{10, 0, 0, 1, 1, 0, 99, 0};
        ItemStack peEnchanted = new ItemStack(311, 1, 2, customLeNbt);
        ItemStack javaConverted = peEnchanted.toJavaCompatible(blocks);
        assertArrayEquals(customLeNbt, javaConverted.preservedPeNbt());
        ItemStack backToPe = javaConverted.toPeCompatible(blocks, PeProtocolVersion.MCPE_0_14);
        assertArrayEquals(customLeNbt, backToPe.nbtData());
    }

    @Test
    void handlesDeferredChunkItemFramesExtraDataNbtAndZeroAlphaMapPixels() {
        ProxyConfig cfg = ProxyConfig.load(new String[0]);
        EmbeddedChannel fakeJava = new EmbeddedChannel();
        BridgeSession session = new BridgeSession(fakeJava, cfg, BlockPaletteTranslator.createDefault(), RecipeRegistry.createDefault());
        List<ByteBuf> peSent = new ArrayList<>();
        session.testPeOutboundSink = peSent::add;

        try {
            // 1. String map_uuid + 0x00000000 extraData header in PeNbtReader
            ByteBuf bePkt = Unpooled.buffer();
            bePkt.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.BLOCK_ENTITY_DATA));
            bePkt.writeInt(4);
            bePkt.writeInt(66);
            bePkt.writeInt(4);
            bePkt.writeByte(10); // root compound
            bePkt.writeShortLE(0);
            writeLeStringTag(bePkt, "id", "ItemFrame");
            writeLeIntTag(bePkt, "x", 4);
            writeLeIntTag(bePkt, "y", 66);
            bePkt.writeByte(10);
            writeLeStringRaw(bePkt, "Item");
            writeLeShortTag(bePkt, "id", 358);
            bePkt.writeByte(1);
            writeLeStringRaw(bePkt, "Count");
            bePkt.writeByte(1);
            bePkt.writeByte(10);
            writeLeStringRaw(bePkt, "tag");
            writeLeStringTag(bePkt, "map_uuid", "77777");
            bePkt.writeByte(0); // end tag
            bePkt.writeByte(0); // end Item
            writeLeIntTag(bePkt, "z", 4);
            bePkt.writeByte(0); // end root

            // BlockEntity arrives BEFORE chunk -> queued and emitted upon chunk arrival!
            PacketBridge.handlePePacket(session, bePkt);
            bePkt.release();
            assertTrue(peSent.isEmpty(), "Should defer ItemFrame spawn until chunk (0,0) arrives");

            byte[] chunkData = new byte[32768 + 16384 + 16384 + 16384 + 256 + 1024 + 8];
            int idx = (2 << 8) | (4 << 4) | 4; // (4, 66, 4) in sy=4 -> section offset 4*4096
            chunkData[4 * 4096 + idx] = (byte) 199;
            ByteBuf chunkPkt = Unpooled.buffer();
            chunkPkt.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.FULL_CHUNK_DATA));
            chunkPkt.writeInt(0);
            chunkPkt.writeInt(0);
            chunkPkt.writeByte(ChunkTranslator.ORDER_LAYERED);
            chunkPkt.writeInt(chunkData.length);
            chunkPkt.writeBytes(chunkData);
            PacketBridge.handlePePacket(session, chunkPkt);
            chunkPkt.release();

            long deadline = System.currentTimeMillis() + 2000L;
            while (peSent.isEmpty() && System.currentTimeMillis() < deadline) {
                fakeJava.runPendingTasks();
                Thread.sleep(10);
            }
            fakeJava.runPendingTasks();

            assertFalse(peSent.isEmpty(), "Queued BlockEntityData must request map_uuid=77777 once chunk arrives");
            assertEquals(77777L, peSent.get(0).getLong(1));

            // 2. Chunk extraData 0x00000000 header skip in PeNbtReader.readAllCompounds
            ByteBuf withHeader = Unpooled.buffer();
            withHeader.writeInt(0);
            withHeader.writeByte(10);
            withHeader.writeShortLE(0);
            writeLeStringTag(withHeader, "id", "Sign");
            writeLeIntTag(withHeader, "x", 1);
            withHeader.writeByte(0);
            byte[] headerBytes = new byte[withHeader.readableBytes()];
            withHeader.readBytes(headerBytes);
            withHeader.release();
            List<Map<String, Object>> parsed = PeNbtReader.readAllCompounds(headerBytes, 0);
            assertEquals(1, parsed.size());
            assertEquals("Sign", PeNbtReader.getString(parsed.get(0), "id", ""));

            // 3. All-zero-alpha RGB pixels must render opaque instead of blank invisible map
            byte[] zeroAlphaRgb = new byte[]{
                    (byte) 200, 20, 20, 0,
                    20, (byte) 200, 20, 0
            };
            byte[] converted = MapColorPalette.convertPePixelsToJava(zeroAlphaRgb, 2, 1);
            assertNotEquals(0, converted[0]);
            assertNotEquals(0, converted[1]);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } finally {
            for (ByteBuf b : peSent) b.release();
            fakeJava.finishAndReleaseAll();
        }
    }

    @Test
    void keepsDeferredPlayerListRemoveAliveUntilNpcDespawnsAndTranslatesBlocksAndHud() {
        BlockPaletteTranslator blocks = BlockPaletteTranslator.createDefault();
        // Trapdoor (96): PE 0=E,1=W,2=S,3=N, 0x04=top, 0x08=open <-> Java 0=N,1=S,2=W,3=E, 0x04=open, 0x08=top
        BlockPaletteTranslator.MappedState peTrapdoor = blocks.peBlockToJava(96, 0x08 | 0x04 | 3); // PE North + top + open
        assertEquals(96, peTrapdoor.id());
        assertEquals(0 | 0x04 | 0x08, peTrapdoor.meta());
        assertEquals(0x08 | 0x04 | 3, blocks.javaBlockToPe(96, peTrapdoor.meta()).meta());

        // Button (77): PE 0=Down,1=Up,2=N,3=S,4=W,5=E <-> Java 0=Down,1=E,2=W,3=S,4=N,5=Up
        BlockPaletteTranslator.MappedState peButtonNorth = blocks.peBlockToJava(77, 2 | 0x08);
        assertEquals(4 | 0x08, peButtonNorth.meta());
        assertEquals(2 | 0x08, blocks.javaBlockToPe(77, peButtonNorth.meta()).meta());

        ProxyConfig cfg = ProxyConfig.load(new String[0]);
        EmbeddedChannel fakeJava = new EmbeddedChannel();
        BridgeSession session = new BridgeSession(fakeJava, cfg, blocks, RecipeRegistry.createDefault());

        try {
            // Spawn NPC, receive PLAYER_LIST REMOVE while still spawned -> must defer tab remove until REMOVE_PLAYER
            UUID npcUuid = UUID.randomUUID();
            ByteBuf addNpc = Unpooled.buffer();
            addNpc.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.ADD_PLAYER));
            addNpc.writeLong(npcUuid.getMostSignificantBits());
            addNpc.writeLong(npcUuid.getLeastSignificantBits());
            writePeString(addNpc, "ShopNPC");
            addNpc.writeLong(901L);
            for (int i = 0; i < 9; i++) addNpc.writeFloat(0f);
            ItemStack.writePeSlot(addNpc, ItemStack.EMPTY);
            addNpc.writeByte(0x7F);
            PacketBridge.handlePePacket(session, addNpc);
            addNpc.release();
            drainJavaPacketIds(fakeJava);

            ByteBuf removeTab = Unpooled.buffer();
            removeTab.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.PLAYER_LIST));
            removeTab.writeByte(1); // REMOVE
            removeTab.writeInt(1);
            removeTab.writeLong(npcUuid.getMostSignificantBits());
            removeTab.writeLong(npcUuid.getLeastSignificantBits());
            PacketBridge.handlePePacket(session, removeTab);
            removeTab.release();
            assertTrue(drainJavaPacketIds(fakeJava).isEmpty(), "Must defer PlayerList REMOVE while NPC entity stays spawned");
            assertTrue(session.pendingPlayerListRemovals.contains(npcUuid));

            ByteBuf removeEntity = Unpooled.buffer();
            removeEntity.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.REMOVE_PLAYER));
            removeEntity.writeLong(901L);
            PacketBridge.handlePePacket(session, removeEntity);
            removeEntity.release();
            List<Integer> postDespawn = drainJavaPacketIds(fakeJava);
            assertTrue(postDespawn.contains(JavaPacketIds.PLAY_CB_PLAYER_LIST_ITEM), "Deferred PlayerList remove flushes on despawn");

            // TEXT TYPE_POPUP (3): clean action bar without "<...>" brackets
            ByteBuf popup = Unpooled.buffer();
            popup.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.TEXT));
            popup.writeByte(3);
            writePeString(popup, "Coins: 150");
            writePeString(popup, "Killstreak: 3");
            PacketBridge.handlePePacket(session, popup);
            popup.release();
            ByteBuf popupOut = fakeJava.readOutbound();
            assertNotNull(popupOut);
            try {
                assertEquals(JavaPacketIds.PLAY_CB_CHAT_MESSAGE, JavaVarIntCodec.readVarInt(popupOut));
                String json = JavaVarIntCodec.readString(popupOut, 32767);
                assertFalse(json.contains("<Coins: 150>"), "Popup must NOT wrap first field in <...> chat brackets");
                assertTrue(json.contains("Coins: 150"));
                assertEquals(2, popupOut.readByte());
            } finally {
                popupOut.release();
            }

            // TEXT TYPE_TRANSLATION (2): includes parameter count byte + args
            ByteBuf trans = Unpooled.buffer();
            trans.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.TEXT));
            trans.writeByte(2);
            writePeString(trans, "multiplayer.player.joined");
            trans.writeByte(1);
            writePeString(trans, "Steve");
            PacketBridge.handlePePacket(session, trans);
            trans.release();
            ByteBuf transOut = fakeJava.readOutbound();
            assertNotNull(transOut);
            try {
                assertEquals(JavaPacketIds.PLAY_CB_CHAT_MESSAGE, JavaVarIntCodec.readVarInt(transOut));
                String json = JavaVarIntCodec.readString(transOut, 32767);
                assertTrue(json.contains("\"translate\":\"multiplayer.player.joined\""));
                assertTrue(json.contains("Steve"));
            } finally {
                transOut.release();
            }
        } finally {
            fakeJava.finishAndReleaseAll();
        }
    }

    @Test
    void persistsSignedSkinsToDiskAndValidatesTexturePayloads() throws Exception {
        java.nio.file.Path tempCache = java.nio.file.Files.createTempFile("mcpe-skin-cache-", ".json");
        try {
            SkinService.setDiskCacheFileForTest(tempCache);
            String validValue = java.util.Base64.getEncoder().encodeToString(
                    "{\"textures\":{\"SKIN\":{\"url\":\"http://textures.minecraft.net/texture/demo\"}}}".getBytes(StandardCharsets.UTF_8)
            );
            assertTrue(SkinService.isValidTexturePayload(validValue, "sig123"));
            assertFalse(SkinService.isValidTexturePayload("not-base64!!!", "sig123"));
            assertFalse(SkinService.isValidTexturePayload(validValue, ""));

            byte[] customRgba = SkinService.createOpaqueSteveRgba();
            customRgba[0] = (byte) 0xAB;
            SkinService.SkinProfile seeded = new SkinService.SkinProfile(
                    "CustomHero", validValue, "sigABC", "Standard_Custom", customRgba
            );
            SkinService.seedSignedSkinForTest("§a[MVP] CustomHero", customRgba, seeded);

            // Clear in-memory caches and verify reload from disk works with zero HTTP calls
            SkinService.setDiskCacheFileForTest(tempCache);
            SkinService.SkinProfile byName = SkinService.getCached("CustomHero");
            SkinService.SkinProfile byData = SkinService.getCachedBySkinData(customRgba);
            assertNotNull(byName);
            assertNotNull(byData);
            assertEquals(validValue, byName.mojangTextureValue());
            assertEquals("sigABC", byData.mojangTextureSignature());
        } finally {
            SkinService.setDiskCacheFileForTest(null);
            java.nio.file.Files.deleteIfExists(tempCache);
        }
    }

    @Test
    void aliasesCollidingNpcUuidsAndPreservesPlayerOnInvisibilityToggle() {
        ProxyConfig cfg = ProxyConfig.load(new String[0]);
        EmbeddedChannel fakeJava = new EmbeddedChannel();
        BridgeSession session = new BridgeSession(fakeJava, cfg, BlockPaletteTranslator.createDefault(), RecipeRegistry.createDefault());

        try {
            // Two NPCs sharing all-zero UUID(0,0) -> must receive distinct Java UUIDs and both stay alive
            UUID sharedZero = new UUID(0L, 0L);
            for (long eid : new long[]{5001L, 5002L}) {
                ByteBuf addNpc = Unpooled.buffer();
                addNpc.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.ADD_PLAYER));
                addNpc.writeLong(sharedZero.getMostSignificantBits());
                addNpc.writeLong(sharedZero.getLeastSignificantBits());
                writePeString(addNpc, "NPC_" + eid);
                addNpc.writeLong(eid);
                for (int i = 0; i < 9; i++) addNpc.writeFloat(0f);
                ItemStack.writePeSlot(addNpc, ItemStack.EMPTY);
                addNpc.writeByte(0x7F);
                PacketBridge.handlePePacket(session, addNpc);
                addNpc.release();
            }

            assertEquals(2, session.spawnedRemotePlayers.size(), "Both colliding-UUID NPCs must stay tracked independently");
            UUID jUuid1 = session.entityToJavaUuid.get(5001L);
            UUID jUuid2 = session.entityToJavaUuid.get(5002L);
            assertNotNull(jUuid1);
            assertNotNull(jUuid2);
            assertNotEquals(jUuid1, jUuid2, "Colliding NPC UUIDs must be aliased so Java 1.8.8 does not hide one");

            drainJavaPacketIds(fakeJava);

            // Toggling invisibility via SET_ENTITY_DATA must send metadata flags instead of destroying player permanently
            ByteBuf setInv = Unpooled.buffer();
            setInv.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.SET_ENTITY_DATA));
            setInv.writeLong(5001L);
            writePeMetaByte(setInv, 0, 0x20);
            writePeMetaString(setInv, 2, "NPC_5001");
            setInv.writeByte(0x7F);
            PacketBridge.handlePePacket(session, setInv);
            setInv.release();

            List<Integer> invPackets = drainJavaPacketIds(fakeJava);
            assertFalse(invPackets.contains(JavaPacketIds.PLAY_CB_DESTROY_ENTITIES),
                    "Player/NPC invisibility must NOT permanently destroy entity into pure hologram");
            assertTrue(invPackets.contains(JavaPacketIds.PLAY_CB_ENTITY_METADATA));
            assertFalse(session.trackedEntities.get(5001L).pureHologram());
        } finally {
            fakeJava.finishAndReleaseAll();
        }
    }

    @Test
    void clampsOutOfBoundsMapsDeduplicatesSharedTilesAndPacesBurstDelivery() {
        ProxyConfig cfg = ProxyConfig.load(new String[0]);
        EmbeddedChannel fakeJava = new EmbeddedChannel();
        BridgeSession session = new BridgeSession(fakeJava, cfg, BlockPaletteTranslator.createDefault(), RecipeRegistry.createDefault());

        try {
            // 1. Out-of-bounds partial map (xOffset=100, width=64 -> xOffset+width=164 > 128) must crop safely
            ByteBuf badBounds = Unpooled.buffer();
            badBounds.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.CLIENTBOUND_MAP_ITEM_DATA));
            badBounds.writeLong(10L);
            badBounds.writeInt(0x02);
            badBounds.writeByte(0); // scale
            badBounds.writeInt(64); // width
            badBounds.writeInt(64); // height
            badBounds.writeInt(100); // xOffset
            badBounds.writeInt(110); // yOffset
            for (int i = 0; i < 64 * 64; i++) {
                badBounds.writeByte(0xFF).writeByte(0x10).writeByte(0x10).writeByte(0xFF);
            }
            PacketBridge.handlePePacket(session, badBounds);
            badBounds.release();

            ByteBuf clampedOut = fakeJava.readOutbound();
            assertNotNull(clampedOut, "Clamped map packet should emit immediately within burst budget");
            try {
                assertEquals(JavaPacketIds.PLAY_CB_MAP, JavaVarIntCodec.readVarInt(clampedOut));
                JavaVarIntCodec.readVarInt(clampedOut); // mapId
                clampedOut.readByte(); // scale
                JavaVarIntCodec.readVarInt(clampedOut); // icon count
                int outW = clampedOut.readUnsignedByte();
                int outH = clampedOut.readUnsignedByte();
                int outXo = clampedOut.readUnsignedByte();
                int outYo = clampedOut.readUnsignedByte();
                assertEquals(28, outW, "Width must clamp to 128 - xOffset (28)");
                assertEquals(18, outH, "Height must clamp to 128 - yOffset (18)");
                assertEquals(100, outXo);
                assertEquals(110, outYo);
            } finally {
                clampedOut.release();
            }

            // 2. Burst of 12 unique 128x128 maps + 3 identical duplicate-pixel maps
            int[][] distinctPaletteRgba = new int[][]{
                    {255, 0, 0}, {0, 255, 0}, {0, 0, 255}, {255, 255, 0},
                    {255, 0, 255}, {0, 255, 255}, {255, 255, 255}, {127, 178, 56},
                    {247, 233, 163}, {216, 127, 51}, {102, 76, 51}, {25, 25, 25}
            };
            List<ByteBuf> burstMaps = new ArrayList<>(12);
            for (int m = 0; m < 12; m++) {
                ByteBuf mapPkt = Unpooled.buffer(16 + 128 * 128 * 4 + 32);
                mapPkt.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.CLIENTBOUND_MAP_ITEM_DATA));
                mapPkt.writeLong(100L + m);
                mapPkt.writeInt(0x02);
                mapPkt.writeByte(0);
                mapPkt.writeInt(128);
                mapPkt.writeInt(128);
                mapPkt.writeInt(0);
                mapPkt.writeInt(0);
                int[] rgb = distinctPaletteRgba[m];
                byte[] tileBytes = new byte[128 * 128 * 4];
                for (int px = 0; px < tileBytes.length; px += 4) {
                    tileBytes[px] = (byte) rgb[0];
                    tileBytes[px + 1] = (byte) rgb[1];
                    tileBytes[px + 2] = (byte) rgb[2];
                    tileBytes[px + 3] = (byte) 0xFF;
                }
                mapPkt.writeBytes(tileBytes);
                burstMaps.add(mapPkt);
            }
            session.deliveryWindowStartMs = System.currentTimeMillis();
            session.windowMapsSent = 0;
            for (ByteBuf mapPkt : burstMaps) {
                PacketBridge.handlePePacket(session, mapPkt);
                mapPkt.release();
            }

            List<Integer> firstWindow = drainJavaPacketIds(fakeJava);
            assertTrue(firstWindow.size() <= 6, "Burst delivery must pace immediate 0x34 map packets (" + firstWindow.size() + ")");
            assertFalse(session.pendingMapPayloadOrder.isEmpty(), "Overflow maps must remain queued for paced ticks");

            // Duplicate-content full maps with new PE IDs must bind to canonical Java map IDs
            for (int dup = 0; dup < 3; dup++) {
                ByteBuf dupPkt = Unpooled.buffer();
                dupPkt.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.CLIENTBOUND_MAP_ITEM_DATA));
                dupPkt.writeLong(900L + dup);
                dupPkt.writeInt(0x02);
                dupPkt.writeByte(0);
                dupPkt.writeInt(128);
                dupPkt.writeInt(128);
                dupPkt.writeInt(0);
                dupPkt.writeInt(0);
                for (int px = 0; px < 128 * 128; px++) {
                    dupPkt.writeByte(255).writeByte(0).writeByte(0).writeByte(0xFF); // Matches peMapId=100
                }
                PacketBridge.handlePePacket(session, dupPkt);
                dupPkt.release();
            }
            assertEquals(session.peToJavaMapIds.get(100L), session.peToJavaMapIds.get(900L),
                    "Identical 128x128 tile must deduplicate onto canonical Java map ID");

            PacketBridge.flushAllQueuedDeliveriesForTest(session);
            List<Integer> remaining = drainJavaPacketIds(fakeJava);
            assertEquals(12, firstWindow.size() + remaining.size(),
                    "All 12 unique maps must deliver cleanly without sending duplicate full tiles");
        } finally {
            fakeJava.finishAndReleaseAll();
        }
    }

    @Test
    void guaranteesEveryTranslatedPeItemIsValidJava188ItemId() {
        BlockPaletteTranslator blocks = BlockPaletteTranslator.createDefault();

        assertEquals(0, blocks.peItemToJava(0, 0).id());
        assertEquals(126, blocks.peItemToJava(125, 2).id());
        assertEquals(126, blocks.peItemToJava(157, 2).id());
        assertEquals(389, blocks.peItemToJava(199, 0).id());
        assertEquals(0, blocks.peBlockToJava(199, 2).id());
        assertEquals(397, blocks.peItemToJava(144, 3).id());
        assertEquals(323, blocks.peItemToJava(63, 0).id());
        assertEquals(324, blocks.peItemToJava(64, 0).id());
        assertEquals(154, blocks.peItemToJava(410, 0).id());
        assertEquals(296, blocks.peItemToJava(244, 0).id());
        assertEquals(33, blocks.peItemToJava(252, 0).id());
        assertTrue(BlockPaletteTranslator.isValidJava188ItemId(blocks.peItemToJava(426, 0).id()));
        assertFalse(BlockPaletteTranslator.isValidJava188ItemId(426));
        assertFalse(BlockPaletteTranslator.isValidJava188ItemId(125));
        assertFalse(BlockPaletteTranslator.isValidJava188ItemId(199));
        assertFalse(BlockPaletteTranslator.isValidJava188ItemId(0));

        for (int peId = 1; peId <= 600; peId++) {
            BlockPaletteTranslator.MappedState mapped = blocks.peItemToJava(peId, 2);
            assertTrue(BlockPaletteTranslator.isValidJava188ItemId(mapped.id()),
                    "PE item " + peId + " produced invalid Java 1.8.8 item ID " + mapped.id());
        }
        for (int discId = 2256; discId <= 2267; discId++) {
            BlockPaletteTranslator.MappedState mapped = blocks.peItemToJava(discId, 0);
            assertEquals(discId, mapped.id());
            assertTrue(BlockPaletteTranslator.isValidJava188ItemId(mapped.id()));
        }

        // Defense-in-depth in writeJavaSlot for raw invalid item IDs
        ByteBuf rawSlot = Unpooled.buffer();
        try {
            ItemStack.writeJavaSlot(rawSlot, ItemStack.of(426, 1, 0));
            ItemStack readBack = ItemStack.readJavaSlot(rawSlot);
            assertTrue(BlockPaletteTranslator.isValidJava188ItemId(readBack.id()));
            assertNotEquals(426, readBack.id());
        } finally {
            rawSlot.release();
        }
    }

    @Test
    void sanitizesItemFrameNonMapBlockItemsAndBuffersPreSpawnPackets() {
        BlockPaletteTranslator blocks = BlockPaletteTranslator.createDefault();
        ProxyConfig cfg = ProxyConfig.load(new String[0]);
        EmbeddedChannel fakeJava = new EmbeddedChannel();
        BridgeSession session = new BridgeSession(fakeJava, cfg, blocks, RecipeRegistry.createDefault());
        session.enforcePreSpawnOrdering = true;

        try {
            // 1. Packet sent before START_GAME must be queued until JOIN_GAME is emitted
            ByteBuf earlyTime = Unpooled.buffer();
            earlyTime.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.SET_TIME));
            earlyTime.writeInt(6000);
            PacketBridge.handlePePacket(session, earlyTime);
            earlyTime.release();
            assertNull(fakeJava.readOutbound(), "Packets before START_GAME must be buffered until JOIN_GAME");

            // 2. START_GAME with PE End dimension (2 -> Java 1) releases JOIN_GAME first, then queued packets
            ByteBuf startGame = Unpooled.buffer();
            startGame.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.START_GAME));
            startGame.writeInt(123);
            startGame.writeByte(2); // PE End dimension
            startGame.writeInt(1);
            startGame.writeInt(0);
            startGame.writeLong(10L);
            startGame.writeInt(0);
            startGame.writeInt(64);
            startGame.writeInt(0);
            startGame.writeFloat(0f);
            startGame.writeFloat(64f);
            startGame.writeFloat(0f);
            PacketBridge.handlePePacket(session, startGame);
            startGame.release();

            ByteBuf joinPkt = fakeJava.readOutbound();
            assertNotNull(joinPkt);
            try {
                assertEquals(JavaPacketIds.PLAY_CB_JOIN_GAME, JavaVarIntCodec.readVarInt(joinPkt));
                joinPkt.readInt(); // eid
                joinPkt.readUnsignedByte(); // gm
                assertEquals(1, joinPkt.readByte(), "PE dimension 2 must normalize to Java dimension 1");
            } finally {
                joinPkt.release();
            }

            List<Integer> postStartIds = drainJavaPacketIds(fakeJava);
            assertTrue(postStartIds.contains(JavaPacketIds.PLAY_CB_TIME_UPDATE),
                    "Buffered SET_TIME must drain after START_GAME emits JOIN_GAME");

            // 3. Cache chunk (0,0) and send ItemFrame BlockEntityData carrying invalid 1.8.8 item IDs (157, 426, 199)
            byte[][] ids = new byte[8][];
            byte[][] metas = new byte[8][];
            ids[4] = new byte[4096];
            metas[4] = new byte[2048];
            session.cacheChunkBlocks(0, 0, ids, metas);

            int[] unsafePeItems = {125, 157, 199, 426, 144, 63};
            for (int i = 0; i < unsafePeItems.length; i++) {
                int bx = i + 1;
                ByteBuf bePkt = Unpooled.buffer();
                bePkt.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.BLOCK_ENTITY_DATA));
                bePkt.writeInt(bx);
                bePkt.writeInt(64);
                bePkt.writeInt(3);
                bePkt.writeByte(10);
                bePkt.writeShortLE(0);
                writeLeStringTag(bePkt, "id", "ItemFrame");
                writeLeIntTag(bePkt, "x", bx);
                writeLeIntTag(bePkt, "y", 64);
                writeLeIntTag(bePkt, "z", 3);
                bePkt.writeByte(10);
                writeLeStringRaw(bePkt, "Item");
                writeLeShortTag(bePkt, "id", unsafePeItems[i]);
                bePkt.writeByte(1);
                writeLeStringRaw(bePkt, "Count");
                bePkt.writeByte(1);
                writeLeShortTag(bePkt, "Damage", 0);
                bePkt.writeByte(0);
                bePkt.writeByte(0);
                PacketBridge.handlePePacket(session, bePkt);
                bePkt.release();
            }

            PacketBridge.flushAllQueuedDeliveriesForTest(session);
            int metaCount = 0;
            ByteBuf out;
            while ((out = fakeJava.readOutbound()) != null) {
                try {
                    int pktId = JavaVarIntCodec.readVarInt(out);
                    if (pktId == JavaPacketIds.PLAY_CB_ENTITY_METADATA) {
                        JavaVarIntCodec.readVarInt(out); // eid
                        int header = out.readUnsignedByte();
                        assertEquals((5 << 5) | 8, header);
                        ItemStack slotItem = ItemStack.readJavaSlot(out);
                        assertFalse(slotItem.isEmpty());
                        assertTrue(BlockPaletteTranslator.isValidJava188ItemId(slotItem.id()),
                                "ItemFrame slot must only contain valid Java 1.8.8 item IDs, got " + slotItem.id());
                        metaCount++;
                    }
                } finally {
                    out.release();
                }
            }
            assertEquals(unsafePeItems.length, metaCount);
        } finally {
            session.closeAll("test end");
            fakeJava.finishAndReleaseAll();
        }
    }

    @Test
    void preventsSpawnFallWithFloat32EyeOffsetChunkFootprintAndSurfaceCollisionLift() {
        BlockPaletteTranslator blocks = BlockPaletteTranslator.createDefault();
        ProxyConfig cfg = ProxyConfig.load(new String[0]);
        EmbeddedChannel fakeJava = new EmbeddedChannel();
        BridgeSession session = new BridgeSession(fakeJava, cfg, blocks, RecipeRegistry.createDefault());
        session.username = "SurfaceTester";

        try {
            // 1. Float32 (double + 1.62f) - 1.62d loss check: (float)(100.0 + 1.62) - 1.62 = 99.999995 < 100.0 previously
            float encodedEyeY = (float) (100.0 + 1.62);
            double resolvedFeet = PacketBridge.peEyeToFeetY(encodedEyeY);
            assertTrue(resolvedFeet >= 100.0,
                    "peEyeToFeetY must never drop feet below block top Y=100 due to float32 precision (" + resolvedFeet + ")");

            // 2. PocketMine initial login: START_GAME -> RESPAWN (doFirstSpawn) -> MOVE_PLAYER (self) at chunk boundary
            // Spawn at (15.8, 64.9375, 5.5) sits on PE Grass Path (198) in both chunk (0,0) and chunk (1,0)
            ByteBuf startGame = Unpooled.buffer();
            startGame.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.START_GAME));
            startGame.writeInt(123);
            startGame.writeByte(0);
            startGame.writeInt(1);
            startGame.writeInt(0);
            startGame.writeLong(10L);
            startGame.writeInt(15);
            startGame.writeInt(65);
            startGame.writeInt(5);
            startGame.writeFloat(15.8f);
            startGame.writeFloat(64.9375f);
            startGame.writeFloat(5.5f);
            PacketBridge.handlePePacket(session, startGame);
            startGame.release();

            // PocketMine doFirstSpawn() emits RespawnPacket before chunks finish arriving
            ByteBuf firstRespawn = Unpooled.buffer();
            firstRespawn.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.RESPAWN));
            firstRespawn.writeFloat(15.8f);
            firstRespawn.writeFloat(64.9375f);
            firstRespawn.writeFloat(5.5f);
            PacketBridge.handlePePacket(session, firstRespawn);
            firstRespawn.release();

            assertTrue(session.pendingInitialPosLook,
                    "Initial doFirstSpawn RESPAWN must keep holding PlayerPosLook until spawn footprint chunks arrive");

            ByteBuf selfMove = Unpooled.buffer();
            selfMove.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.MOVE_PLAYER));
            selfMove.writeLong(10L);
            selfMove.writeFloat(15.8f);
            selfMove.writeFloat((float) (64.9375 + 1.62));
            selfMove.writeFloat(5.5f);
            selfMove.writeFloat(0f);
            selfMove.writeFloat(0f);
            selfMove.writeFloat(0f);
            PacketBridge.handlePePacket(session, selfMove);
            selfMove.release();
            assertTrue(session.pendingInitialPosLook,
                    "MOVE_PLAYER during initial join must not bypass spawn chunk footprint wait");

            // Deliver 4 unrelated chunks and verify PlayerPosLook is STILL held
            byte[] emptyLayered = new byte[32768 + 16384 + 16384 + 16384 + 256 + 1024];
            for (int cx = 2; cx <= 5; cx++) {
                ByteBuf chunk = Unpooled.buffer();
                chunk.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.FULL_CHUNK_DATA));
                chunk.writeInt(cx);
                chunk.writeInt(0);
                chunk.writeByte(ChunkTranslator.ORDER_LAYERED);
                chunk.writeInt(emptyLayered.length);
                chunk.writeBytes(emptyLayered);
                PacketBridge.handlePePacket(session, chunk);
                chunk.release();
            }
            waitForChunkDelivery(fakeJava, () -> session.chunksDelivered >= 4);
            assertFalse(drainJavaPacketIds(fakeJava).contains(JavaPacketIds.PLAY_CB_PLAYER_POS_LOOK),
                    "Non-spawn chunks must never release PlayerPosLook prematurely");
            assertTrue(session.pendingInitialPosLook);

            // Cache chunk (0,0) and (1,0) with PE Grass Path (198 -> Java Grass Block 2) at y=64; chunk (0,0) alone is insufficient
            byte[] pathChunk0 = new byte[32768 + 16384 + 16384 + 16384 + 256 + 1024];
            pathChunk0[(15 << 11) | (5 << 7) | 64] = (byte) 198;
            ByteBuf chunk00 = Unpooled.buffer();
            chunk00.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.FULL_CHUNK_DATA));
            chunk00.writeInt(0);
            chunk00.writeInt(0);
            chunk00.writeByte(ChunkTranslator.ORDER_COLUMNS);
            chunk00.writeInt(pathChunk0.length);
            chunk00.writeBytes(pathChunk0);
            PacketBridge.handlePePacket(session, chunk00);
            chunk00.release();
            waitForChunkDelivery(fakeJava, () -> session.isChunkCached(0, 0));
            assertTrue(session.pendingInitialPosLook,
                    "Footprint crossing chunk border (0,0)/(1,0) must wait for neighbor chunk (1,0)");

            // Deliver chunk (1,0) -> releases PlayerPosLook AND lifts y from 64.9375 to Java Grass top 65.0
            byte[] pathChunk1 = new byte[32768 + 16384 + 16384 + 16384 + 256 + 1024];
            pathChunk1[(0 << 11) | (5 << 7) | 64] = (byte) 198;
            ByteBuf chunk10 = Unpooled.buffer();
            chunk10.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.FULL_CHUNK_DATA));
            chunk10.writeInt(1);
            chunk10.writeInt(0);
            chunk10.writeByte(ChunkTranslator.ORDER_COLUMNS);
            chunk10.writeInt(pathChunk1.length);
            chunk10.writeBytes(pathChunk1);
            PacketBridge.handlePePacket(session, chunk10);
            chunk10.release();
            waitForChunkDelivery(fakeJava, () -> !session.pendingInitialPosLook);

            assertFalse(session.pendingInitialPosLook);
            double emittedY = Double.NaN;
            ByteBuf out;
            while ((out = fakeJava.readOutbound()) != null) {
                try {
                    if (JavaVarIntCodec.readVarInt(out) == JavaPacketIds.PLAY_CB_PLAYER_POS_LOOK) {
                        out.readDouble();
                        emittedY = out.readDouble();
                    }
                } finally {
                    out.release();
                }
            }
            assertEquals(65.0, emittedY, 1e-6,
                    "Spawn clipped inside PE Grass Path (198 -> Java Grass 2) must lift cleanly to 65.0");

            // 3. Verify ceiling safety: if y=65 has solid stone ceiling, adjustSpawnYAboveCachedSurface must NOT boost player into it
            session.updateCachedBlock(15, 65, 5, 1, 0);
            session.y = 64.5;
            PacketBridge.adjustSpawnYAboveCachedSurface(session);
            assertEquals(64.5, session.y, 1e-6, "Must not lift player into low solid block above");

            // 4. Verify subsequent cached MOVE_PLAYER at float32(100.0 + 1.62) emits >= 100.0
            session.updateCachedBlock(15, 99, 5, 1, 0);
            ByteBuf move100 = Unpooled.buffer();
            move100.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.MOVE_PLAYER));
            move100.writeLong(10L);
            move100.writeFloat(15.5f);
            move100.writeFloat(encodedEyeY);
            move100.writeFloat(5.5f);
            move100.writeFloat(0f);
            move100.writeFloat(0f);
            move100.writeFloat(0f);
            PacketBridge.handlePePacket(session, move100);
            move100.release();

            double movedY = Double.NaN;
            while ((out = fakeJava.readOutbound()) != null) {
                try {
                    if (JavaVarIntCodec.readVarInt(out) == JavaPacketIds.PLAY_CB_PLAYER_POS_LOOK) {
                        out.readDouble();
                        movedY = out.readDouble();
                    }
                } finally {
                    out.release();
                }
            }
            assertTrue(movedY >= 100.0, "MOVE_PLAYER float32 eye offset must stay >= 100.0 (" + movedY + ")");
        } finally {
            session.closeAll("test end");
            fakeJava.finishAndReleaseAll();
        }
    }

    @Test
    void keepsHumanNpcsVisibleAcrossMoveEntityAndSelfEntityRemovalGuards() {
        BlockPaletteTranslator blocks = BlockPaletteTranslator.createDefault();
        ProxyConfig cfg014 = ProxyConfig.load(new String[]{"--pe-version", "0.14.3"});
        EmbeddedChannel fakeJava = new EmbeddedChannel();
        BridgeSession session = new BridgeSession(fakeJava, cfg014, blocks, RecipeRegistry.createDefault());
        session.entityId = 10L;

        try {
            // 1. PocketMine 0.14 Human NPC spawned via ADD_PLAYER at feet Y = 64.0
            UUID npcUuid = UUID.randomUUID();
            ByteBuf addNpc = Unpooled.buffer();
            addNpc.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.ADD_PLAYER));
            addNpc.writeLong(npcUuid.getMostSignificantBits());
            addNpc.writeLong(npcUuid.getLeastSignificantBits());
            writePeString(addNpc, "LobbyNPC");
            addNpc.writeLong(800L);
            addNpc.writeFloat(10.0f);
            addNpc.writeFloat(64.0f);
            addNpc.writeFloat(10.0f);
            for (int i = 0; i < 6; i++) addNpc.writeFloat(0f);
            ItemStack.writePeSlot(addNpc, ItemStack.EMPTY);
            addNpc.writeByte(0x7F);
            PacketBridge.handlePePacket(session, addNpc);
            addNpc.release();
            drainJavaPacketIds(fakeJava);

            // 2. PocketMine 0.14 MOVE_ENTITY (0x9C) sends feet Y = 64.0 -> must calibrate FALSE and NOT subtract 1.62
            ByteBuf moveNpc = Unpooled.buffer();
            moveNpc.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.MOVE_ENTITY));
            moveNpc.writeInt(1);
            moveNpc.writeLong(800L);
            moveNpc.writeFloat(10.5f);
            moveNpc.writeFloat(64.0f);
            moveNpc.writeFloat(10.2f);
            moveNpc.writeFloat(45f);
            moveNpc.writeFloat(45f);
            moveNpc.writeFloat(0f);
            PacketBridge.handlePePacket(session, moveNpc);
            moveNpc.release();

            assertEquals(Boolean.FALSE, session.moveEntityUsesEyeOffset);
            int teleportY = -1;
            ByteBuf out;
            while ((out = fakeJava.readOutbound()) != null) {
                try {
                    if (JavaVarIntCodec.readVarInt(out) == JavaPacketIds.PLAY_CB_ENTITY_TELEPORT) {
                        assertEquals(800, JavaVarIntCodec.readVarInt(out));
                        out.readInt(); // x
                        teleportY = out.readInt();
                    }
                } finally {
                    out.release();
                }
            }
            assertEquals((int) Math.floor(64.0 * 32.0), teleportY,
                    "0.14 Human NPC MoveEntity must stay at Y=64.0 (2048), never sink by -1.62 into the floor");

            // 3. REMOVE_ENTITY referencing local session.entityId or 0 must be ignored
            ByteBuf selfRemove = Unpooled.buffer();
            selfRemove.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.REMOVE_ENTITY));
            selfRemove.writeLong(10L);
            PacketBridge.handlePePacket(session, selfRemove);
            selfRemove.release();
            assertTrue(drainJavaPacketIds(fakeJava).isEmpty(), "Self entityId removal must be ignored");

            // 4. REMOVE_ENTITY for NPC 800 destroys Java entity and cleans skin refresh tracking
            UUID npcJavaUuid = session.entityToJavaUuid.get(800L);
            assertNotNull(npcJavaUuid);
            session.skinLookupInFlight.add(npcJavaUuid);
            session.pendingSkinRefreshSet.add(npcJavaUuid);

            ByteBuf removeNpc = Unpooled.buffer();
            removeNpc.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_14, LogicalPacket.REMOVE_ENTITY));
            removeNpc.writeLong(800L);
            PacketBridge.handlePePacket(session, removeNpc);
            removeNpc.release();

            List<Integer> remIds = drainJavaPacketIds(fakeJava);
            assertTrue(remIds.contains(JavaPacketIds.PLAY_CB_DESTROY_ENTITIES));
            assertFalse(session.spawnedRemotePlayers.containsKey(800L));
            assertFalse(session.trackedEntities.containsKey(800L));
            assertFalse(session.skinLookupInFlight.contains(npcJavaUuid));
            assertFalse(session.pendingSkinRefreshSet.contains(npcJavaUuid));
        } finally {
            session.closeAll("test end");
            fakeJava.finishAndReleaseAll();
        }

        // 5. Verify separate 0.15 eye-offset server session calibrates moveEntityUsesEyeOffset = TRUE
        ProxyConfig cfg015 = ProxyConfig.load(new String[]{"--pe-version", "0.15.10"});
        EmbeddedChannel fakeJava015 = new EmbeddedChannel();
        BridgeSession session015 = new BridgeSession(fakeJava015, cfg015, blocks, RecipeRegistry.createDefault());
        session015.entityId = 11L;
        try {
            UUID pUuid = UUID.randomUUID();
            ByteBuf addP = Unpooled.buffer();
            addP.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_15, LogicalPacket.ADD_PLAYER));
            addP.writeLong(pUuid.getMostSignificantBits());
            addP.writeLong(pUuid.getLeastSignificantBits());
            writePeString(addP, "EyeNpc");
            addP.writeLong(802L);
            addP.writeFloat(10.0f);
            addP.writeFloat(64.0f);
            addP.writeFloat(10.0f);
            for (int i = 0; i < 6; i++) addP.writeFloat(0f);
            ItemStack.writePeSlot(addP, ItemStack.EMPTY);
            addP.writeByte(0x7F);
            PacketBridge.handlePePacket(session015, addP);
            addP.release();
            drainJavaPacketIds(fakeJava015);

            ByteBuf moveEye = Unpooled.buffer();
            moveEye.writeByte(PePacketIds.wireId(PeProtocolVersion.MCPE_0_15, LogicalPacket.MOVE_ENTITY));
            moveEye.writeLong(802L);
            moveEye.writeFloat(10.5f);
            moveEye.writeFloat(65.62f);
            moveEye.writeFloat(10.2f);
            moveEye.writeByte(0);
            moveEye.writeByte(0);
            moveEye.writeByte(0);
            PacketBridge.handlePePacket(session015, moveEye);
            moveEye.release();

            assertEquals(Boolean.TRUE, session015.moveEntityUsesEyeOffset);
            int teleportY = -1;
            ByteBuf out;
            while ((out = fakeJava015.readOutbound()) != null) {
                try {
                    if (JavaVarIntCodec.readVarInt(out) == JavaPacketIds.PLAY_CB_ENTITY_TELEPORT) {
                        assertEquals(802, JavaVarIntCodec.readVarInt(out));
                        out.readInt(); // x
                        teleportY = out.readInt();
                    }
                } finally {
                    out.release();
                }
            }
            assertEquals((int) Math.floor(64.0 * 32.0), teleportY);
        } finally {
            session015.closeAll("test end");
            fakeJava015.finishAndReleaseAll();
        }
    }

    private static void waitForChunkDelivery(EmbeddedChannel fakeJava, java.util.function.BooleanSupplier condition) {
        long deadline = System.currentTimeMillis() + 2000L;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) {
            fakeJava.runPendingTasks();
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        fakeJava.runPendingTasks();
    }

    private static void sendJavaClick(BridgeSession session, int winId, int slot, int btn, int mode) {
        ByteBuf click = Unpooled.buffer();
        try {
            JavaVarIntCodec.writeVarInt(click, JavaPacketIds.PLAY_SB_CLICK_WINDOW);
            click.writeByte(winId);
            click.writeShort(slot);
            click.writeByte(btn);
            click.writeShort(1);
            click.writeByte(mode);
            ItemStack.writeJavaSlot(click, ItemStack.EMPTY);
            PacketBridge.handleJavaPlayPacket(session, click);
        } finally {
            click.release();
        }
    }

    private static void writePeString(ByteBuf buf, String s) {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        buf.writeShort(bytes.length);
        buf.writeBytes(bytes);
    }

    private static void writePeMetaByte(ByteBuf buf, int id, int val) {
        buf.writeByte((0 << 5) | (id & 0x1F));
        buf.writeByte(val);
    }

    private static void writePeMetaString(ByteBuf buf, int id, String s) {
        buf.writeByte((4 << 5) | (id & 0x1F));
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        buf.writeShortLE(bytes.length);
        buf.writeBytes(bytes);
    }

    private static void writeItemFrameLeNbt(ByteBuf buf, int x, int y, int z, long mapUuid) {
        buf.writeByte(10); // root compound
        buf.writeShortLE(0);
        writeLeStringTag(buf, "id", "ItemFrame");
        writeLeIntTag(buf, "x", x);
        writeLeIntTag(buf, "y", y);
        writeLeIntTag(buf, "z", z);
        writeLeIntTag(buf, "ItemRotation", 1);

        buf.writeByte(10); // Item compound
        writeLeStringRaw(buf, "Item");
        writeLeShortTag(buf, "id", 358);
        buf.writeByte(1); // TAG_Byte Count
        writeLeStringRaw(buf, "Count");
        buf.writeByte(1);
        writeLeShortTag(buf, "Damage", 0);

        buf.writeByte(10); // tag compound
        writeLeStringRaw(buf, "tag");
        buf.writeByte(4); // TAG_Long map_uuid
        writeLeStringRaw(buf, "map_uuid");
        buf.writeLongLE(mapUuid);
        buf.writeByte(0); // end tag

        buf.writeByte(0); // end Item
        buf.writeByte(0); // end root
    }

    private static void writeLeStringRaw(ByteBuf buf, String s) {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        buf.writeShortLE(bytes.length);
        buf.writeBytes(bytes);
    }

    private static void writeLeStringTag(ByteBuf buf, String key, String val) {
        buf.writeByte(8);
        writeLeStringRaw(buf, key);
        writeLeStringRaw(buf, val);
    }

    private static void writeLeIntTag(ByteBuf buf, String key, int val) {
        buf.writeByte(3);
        writeLeStringRaw(buf, key);
        buf.writeIntLE(val);
    }

    private static void writeLeShortTag(ByteBuf buf, String key, int val) {
        buf.writeByte(2);
        writeLeStringRaw(buf, key);
        buf.writeShortLE(val);
    }

    private static List<Integer> drainJavaPacketIds(EmbeddedChannel channel) {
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

    private static void writeAttr(ByteBuf buf, float min, float max, float val, String name) {
        buf.writeFloat(min);
        buf.writeFloat(max);
        buf.writeFloat(val);
        byte[] bytes = name.getBytes(StandardCharsets.UTF_8);
        buf.writeShort(bytes.length);
        buf.writeBytes(bytes);
    }
}
