package com.mcpebridge.registry;

import com.mcpebridge.protocol.pe.PeProtocolVersion;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * Bidirectional block & item ID/metadata translator between
 * Minecraft Java Edition 1.8.8 (Protocol 47) and MCPE 0.14.x–0.15.10 (Protocols 41–84).
 * Supports version-aware 0.15.x Pistons & Observer blocks plus graceful fallbacks for 0.14.x.
 */
public final class BlockPaletteTranslator {

    public record MappedState(int id, int meta, boolean fallbackUsed) {
        public int toJavaPacked() {
            return ((id & 0xFFF) << 4) | (meta & 0x0F);
        }
    }

    private final MappedState[] peToJavaBlocks = new MappedState[256];
    private final MappedState[] javaToPe014Blocks = new MappedState[256];
    private final MappedState[] javaToPe015Blocks = new MappedState[256];
    private final Map<Integer, MappedState> peToJavaItems = new HashMap<>();
    private final Map<Integer, MappedState> javaToPeItems = new HashMap<>();
    private final Map<String, MappedState> modernNameToJava = new HashMap<>();

    private BlockPaletteTranslator() {
    }

    public static BlockPaletteTranslator createDefault() {
        BlockPaletteTranslator t = new BlockPaletteTranslator();
        t.initDefaults();
        return t;
    }

    private void initDefaults() {
        // 1:1 baseline for classic IDs 0..175 where Java 1.8.8 and PE 0.14.x/0.15.x share semantics
        for (int id = 0; id < 256; id++) {
            peToJavaBlocks[id] = new MappedState(1, 0, true); // safe Stone fallback
            javaToPe014Blocks[id] = new MappedState(1, 0, true);
            javaToPe015Blocks[id] = new MappedState(1, 0, true);
        }

        int[] sharedIds = {
                0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20,
                21, 22, 23, 24, 25, 26, 27, 28, 30, 31, 32, 35, 37, 38, 39, 40, 41, 42, 43,
                44, 45, 46, 47, 48, 49, 50, 51, 52, 53, 54, 56, 57, 58, 59, 60, 61, 62, 63,
                64, 65, 66, 67, 68, 70, 71, 72, 73, 74, 75, 76, 77, 78, 79, 80, 81, 82, 83,
                85, 86, 87, 88, 89, 90, 91, 92, 93, 94, 96, 97, 98, 99, 100, 101, 102, 103, 104, 105,
                106, 107, 108, 109, 110, 111, 112, 113, 114, 115, 116, 117, 118, 120, 121,
                123, 124, 127, 128, 129, 130, 131, 132, 133, 134, 135, 136, 139, 140, 141,
                142, 143, 145, 146, 147, 148, 151, 152, 153, 154, 155, 156, 159, 161, 162,
                163, 164, 165, 167, 170, 171, 172, 173, 174, 175
        };
        for (int id : sharedIds) {
            peToJavaBlocks[id] = new MappedState(id, 0, false);
            javaToPe014Blocks[id] = new MappedState(id, 0, false);
            javaToPe015Blocks[id] = new MappedState(id, 0, false);
        }

        // PE 0.14.x–0.15.10 block mappings -> Java 1.8.8
        peToJavaBlocks[23] = new MappedState(23, 0, false);  // Dispenser
        peToJavaBlocks[29] = new MappedState(29, 0, false);  // Sticky Piston (PE 0.15)
        peToJavaBlocks[33] = new MappedState(33, 0, false);  // Piston (PE 0.15)
        peToJavaBlocks[34] = new MappedState(34, 0, false);  // Piston Arm/Head (PE 0.15)
        peToJavaBlocks[95] = new MappedState(166, 0, true);  // Invisible Bedrock -> Barrier
        peToJavaBlocks[125] = new MappedState(125, 0, false);
        peToJavaBlocks[126] = new MappedState(126, 0, false);
        peToJavaBlocks[157] = new MappedState(125, 0, false); // PE Double Wooden Slab -> Java 125
        peToJavaBlocks[158] = new MappedState(126, 0, false); // PE Wooden Slab -> Java 126
        peToJavaBlocks[198] = new MappedState(2, 0, true);    // PE Grass Path -> Grass Block
        peToJavaBlocks[199] = new MappedState(0, 0, false);   // PE Item Frame block -> Air (rendered as Java Entity 71)
        peToJavaBlocks[243] = new MappedState(3, 2, false);   // PE Podzol -> Dirt:Podzol (3:2)
        peToJavaBlocks[244] = new MappedState(59, 0, true);   // PE Beetroot Block -> Wheat Crops
        peToJavaBlocks[245] = new MappedState(58, 0, true);   // PE Stonecutter -> Crafting Table
        peToJavaBlocks[246] = new MappedState(49, 0, true);   // PE Glowing Obsidian -> Obsidian
        peToJavaBlocks[247] = new MappedState(42, 0, true);   // PE Nether Reactor Core -> Iron Block
        peToJavaBlocks[248] = new MappedState(1, 0, true);    // PE Info Update -> Stone
        peToJavaBlocks[249] = new MappedState(1, 0, true);    // PE Info Update 2 -> Stone
        peToJavaBlocks[250] = new MappedState(18, 0, true);   // PE Reserved/Leaves -> Oak Leaves
        peToJavaBlocks[251] = new MappedState(23, 0, true);   // PE 0.15 Observer -> Dispenser
        peToJavaBlocks[252] = new MappedState(34, 0, true);   // PE 0.15 Moving Piston -> Piston Head
        peToJavaBlocks[255] = new MappedState(1, 0, true);

        // Java 1.8.8 -> PE 0.14.x graceful fallbacks (no pistons)
        javaToPe014Blocks[29] = new MappedState(5, 0, true);     // Sticky Piston (0.15 only) -> Planks
        javaToPe014Blocks[33] = new MappedState(5, 0, true);     // Piston (0.15 only) -> Planks
        javaToPe014Blocks[34] = new MappedState(0, 0, true);     // Piston Head -> Air
        applyCommonJavaToPeFallbacks(javaToPe014Blocks);

        // Java 1.8.8 -> PE 0.15.x (Pistons 29, 33, 34 exist natively!)
        System.arraycopy(javaToPe014Blocks, 0, javaToPe015Blocks, 0, 256);
        javaToPe015Blocks[29] = new MappedState(29, 0, false);   // Sticky Piston native in 0.15+
        javaToPe015Blocks[33] = new MappedState(33, 0, false);   // Piston native in 0.15+
        javaToPe015Blocks[34] = new MappedState(34, 0, false);   // Piston Arm native in 0.15+

        // PE items -> Java 1.8.8 items
        peToJavaItems.put(457, new MappedState(296, 0, true)); // Beetroot -> Wheat
        peToJavaItems.put(458, new MappedState(295, 0, true)); // Beetroot Seeds -> Wheat Seeds
        peToJavaItems.put(459, new MappedState(282, 0, true)); // Beetroot Soup -> Mushroom Stew
        peToJavaItems.put(416, new MappedState(416, 0, false)); // Horse/Armor/Lead/NameTag parity in 0.15
        peToJavaItems.put(420, new MappedState(420, 0, false)); // Lead (0.15)
        peToJavaItems.put(421, new MappedState(421, 0, false)); // Name Tag (0.15)
        peToJavaItems.put(444, new MappedState(288, 0, true)); // Elytra/Future -> Feather

        // Java 1.8.8 items -> PE 0.14.x/0.15.x items
        javaToPeItems.put(409, new MappedState(331, 0, true)); // Prismarine Shard -> Redstone
        javaToPeItems.put(410, new MappedState(348, 0, true)); // Prismarine Crystals -> Glowstone Dust
        javaToPeItems.put(415, new MappedState(334, 0, true)); // Rabbit Hide -> Leather
        javaToPeItems.put(416, new MappedState(280, 0, true)); // Armor Stand -> Stick
        javaToPeItems.put(423, new MappedState(363, 0, true)); // Raw Mutton -> Raw Beef
        javaToPeItems.put(424, new MappedState(364, 0, true)); // Cooked Mutton -> Steak
        javaToPeItems.put(425, new MappedState(323, 0, true)); // Banner -> Sign

        // Modern palette string names (used when parsing paletted sub-chunk sections)
        modernNameToJava.put("minecraft:air", new MappedState(0, 0, false));
        modernNameToJava.put("minecraft:stone", new MappedState(1, 0, false));
        modernNameToJava.put("minecraft:granite", new MappedState(1, 1, false));
        modernNameToJava.put("minecraft:diorite", new MappedState(1, 3, false));
        modernNameToJava.put("minecraft:andesite", new MappedState(1, 5, false));
        modernNameToJava.put("minecraft:grass", new MappedState(2, 0, false));
        modernNameToJava.put("minecraft:grass_block", new MappedState(2, 0, false));
        modernNameToJava.put("minecraft:dirt", new MappedState(3, 0, false));
        modernNameToJava.put("minecraft:podzol", new MappedState(3, 2, false));
        modernNameToJava.put("minecraft:cobblestone", new MappedState(4, 0, false));
        modernNameToJava.put("minecraft:planks", new MappedState(5, 0, false));
        modernNameToJava.put("minecraft:oak_planks", new MappedState(5, 0, false));
        modernNameToJava.put("minecraft:bedrock", new MappedState(7, 0, false));
        modernNameToJava.put("minecraft:water", new MappedState(9, 0, false));
        modernNameToJava.put("minecraft:flowing_water", new MappedState(8, 0, false));
        modernNameToJava.put("minecraft:lava", new MappedState(11, 0, false));
        modernNameToJava.put("minecraft:sand", new MappedState(12, 0, false));
        modernNameToJava.put("minecraft:gravel", new MappedState(13, 0, false));
        modernNameToJava.put("minecraft:gold_ore", new MappedState(14, 0, false));
        modernNameToJava.put("minecraft:iron_ore", new MappedState(15, 0, false));
        modernNameToJava.put("minecraft:coal_ore", new MappedState(16, 0, false));
        modernNameToJava.put("minecraft:log", new MappedState(17, 0, false));
        modernNameToJava.put("minecraft:oak_log", new MappedState(17, 0, false));
        modernNameToJava.put("minecraft:leaves", new MappedState(18, 0, false));
        modernNameToJava.put("minecraft:glass", new MappedState(20, 0, false));
        modernNameToJava.put("minecraft:sandstone", new MappedState(24, 0, false));
        modernNameToJava.put("minecraft:sticky_piston", new MappedState(29, 0, false));
        modernNameToJava.put("minecraft:piston", new MappedState(33, 0, false));
        modernNameToJava.put("minecraft:wool", new MappedState(35, 0, false));
        modernNameToJava.put("minecraft:obsidian", new MappedState(49, 0, false));
        modernNameToJava.put("minecraft:torch", new MappedState(50, 0, false));
        modernNameToJava.put("minecraft:chest", new MappedState(54, 0, false));
        modernNameToJava.put("minecraft:crafting_table", new MappedState(58, 0, false));
        modernNameToJava.put("minecraft:furnace", new MappedState(61, 0, false));
        modernNameToJava.put("minecraft:observer", new MappedState(23, 0, true));
        modernNameToJava.put("minecraft:stonecutter", new MappedState(58, 0, true));
        modernNameToJava.put("minecraft:netherreactor", new MappedState(42, 0, true));
        modernNameToJava.put("minecraft:glowingobsidian", new MappedState(49, 0, true));
    }

    private static void applyCommonJavaToPeFallbacks(MappedState[] table) {
        table[84] = new MappedState(25, 0, true);    // Jukebox -> Note Block
        table[95] = new MappedState(20, 0, true);    // Stained Glass -> Glass
        table[119] = new MappedState(90, 0, true);   // End Portal -> Nether Portal
        table[122] = new MappedState(49, 0, true);   // Dragon Egg -> Obsidian
        table[137] = new MappedState(45, 0, true);   // Command Block -> Bricks
        table[138] = new MappedState(89, 0, true);   // Beacon -> Glowstone
        table[144] = new MappedState(86, 0, true);   // Mob Head -> Pumpkin
        table[149] = new MappedState(151, 0, true);  // Comparator -> Daylight Sensor
        table[150] = new MappedState(151, 0, true);
        table[160] = new MappedState(102, 0, true);  // Stained Glass Pane -> Glass Pane
        table[166] = new MappedState(95, 0, true);   // Barrier -> Invisible Bedrock
        table[168] = new MappedState(98, 0, true);   // Prismarine -> Stone Bricks
        table[169] = new MappedState(89, 0, true);   // Sea Lantern -> Glowstone
        table[176] = new MappedState(63, 0, true);   // Standing Banner -> Standing Sign
        table[177] = new MappedState(68, 0, true);   // Wall Banner -> Wall Sign
        table[178] = new MappedState(151, 0, true);  // Inverted Daylight Sensor -> Daylight Sensor
        table[179] = new MappedState(24, 0, true);   // Red Sandstone -> Sandstone
        table[180] = new MappedState(128, 0, true);  // Red Sandstone Stairs -> Sandstone Stairs
        table[181] = new MappedState(43, 1, true);   // Double Red Sandstone Slab -> Sandstone Double Slab
        table[182] = new MappedState(44, 1, true);   // Red Sandstone Slab -> Sandstone Slab
        table[183] = new MappedState(107, 0, true);  // Spruce Fence Gate -> Fence Gate
        table[184] = new MappedState(107, 0, true);  // Birch Fence Gate -> Fence Gate
        table[185] = new MappedState(107, 0, true);  // Jungle Fence Gate -> Fence Gate
        table[186] = new MappedState(107, 0, true);  // Dark Oak Fence Gate -> Fence Gate
        table[187] = new MappedState(107, 0, true);  // Acacia Fence Gate -> Fence Gate
        table[188] = new MappedState(85, 1, false);  // Spruce Fence -> PE Fence:1
        table[189] = new MappedState(85, 2, false);  // Birch Fence -> PE Fence:2
        table[190] = new MappedState(85, 3, false);  // Jungle Fence -> PE Fence:3
        table[191] = new MappedState(85, 5, false);  // Dark Oak Fence -> PE Fence:5
        table[192] = new MappedState(85, 4, false);  // Acacia Fence -> PE Fence:4
        table[193] = new MappedState(64, 0, true);   // Spruce Door -> Oak Door
        table[194] = new MappedState(64, 0, true);   // Birch Door -> Oak Door
        table[195] = new MappedState(64, 0, true);   // Jungle Door -> Oak Door
        table[196] = new MappedState(64, 0, true);   // Acacia Door -> Oak Door
        table[197] = new MappedState(64, 0, true);   // Dark Oak Door -> Oak Door
    }

    public MappedState peBlockToJava(int peId, int peMeta) {
        int id = peId & 0xFF;
        int meta = peMeta & 0x0F;

        if (id == 85 && meta >= 1 && meta <= 5) {
            return switch (meta) {
                case 1 -> new MappedState(188, 0, false); // Spruce Fence
                case 2 -> new MappedState(189, 0, false); // Birch Fence
                case 3 -> new MappedState(190, 0, false); // Jungle Fence
                case 4 -> new MappedState(192, 0, false); // Acacia Fence
                case 5 -> new MappedState(191, 0, false); // Dark Oak Fence
                default -> new MappedState(85, 0, false);
            };
        }
        if (id == 96 || id == 167) {
            return new MappedState(id, translateTrapdoorMeta(meta), false);
        }
        if (id == 77 || id == 143) {
            return new MappedState(id, translateButtonMeta(meta), false);
        }
        if (id == 158) {
            return new MappedState(126, meta, false);
        }
        if (id == 157) {
            return new MappedState(125, meta, false);
        }
        if (id == 243) {
            return new MappedState(3, 2, false);
        }

        MappedState base = peToJavaBlocks[id];
        if (base.fallbackUsed()) {
            return base;
        }
        return new MappedState(base.id(), meta, false);
    }

    public MappedState javaBlockToPe(int javaId, int javaMeta) {
        return javaBlockToPe(javaId, javaMeta, PeProtocolVersion.MCPE_0_14);
    }

    public MappedState javaBlockToPe(int javaId, int javaMeta, PeProtocolVersion peVersion) {
        MappedState[] table = (peVersion == PeProtocolVersion.MCPE_0_15) ? javaToPe015Blocks : javaToPe014Blocks;
        if (javaId < 0 || javaId >= table.length) {
            return new MappedState(1, 0, true);
        }
        int meta = javaMeta & 0x0F;
        if (javaId == 96 || javaId == 167) {
            return new MappedState(javaId, translateTrapdoorMeta(meta), false);
        }
        if (javaId == 77 || javaId == 143) {
            return new MappedState(javaId, translateButtonMeta(meta), false);
        }
        MappedState mapped = table[javaId];
        if (mapped.fallbackUsed() || mapped.meta() != 0) {
            return mapped;
        }
        return new MappedState(mapped.id(), meta, false);
    }

    private static int translateTrapdoorMeta(int meta) {
        // Facing 0..3: PE (0=E,1=W,2=S,3=N) <-> Java (0=N,1=S,2=W,3=E) => 3 - facing
        // Flags: PE (0x04=top, 0x08=open) <-> Java (0x04=open, 0x08=top)
        int facing = 3 - (meta & 0x03);
        int bit2To3 = (meta & 0x04) != 0 ? 0x08 : 0x00;
        int bit3To2 = (meta & 0x08) != 0 ? 0x04 : 0x00;
        return facing | bit2To3 | bit3To2;
    }

    private static int translateButtonMeta(int meta) {
        // PE: 0=Down, 1=Up, 2=North, 3=South, 4=West, 5=East (+0x08 powered)
        // Java: 0=Down, 1=East, 2=West, 3=South, 4=North, 5=Up (+0x08 powered)
        int facing = meta & 0x07;
        int powered = meta & 0x08;
        int swapped = switch (facing) {
            case 1 -> 5;
            case 2 -> 4;
            case 4 -> 2;
            case 5 -> 1;
            default -> facing;
        };
        return swapped | powered;
    }

    public MappedState peItemToJava(int peId, int peMeta) {
        if (peId >= 0 && peId < 256) {
            return peBlockToJava(peId, peMeta);
        }
        MappedState override = peToJavaItems.get(peId);
        if (override != null) {
            return override;
        }
        if (peId >= 256 && peId <= 431) {
            return new MappedState(peId, peMeta, false);
        }
        return new MappedState(1, 0, true);
    }

    public MappedState javaItemToPe(int javaId, int javaMeta) {
        return javaItemToPe(javaId, javaMeta, PeProtocolVersion.MCPE_0_14);
    }

    public MappedState javaItemToPe(int javaId, int javaMeta, PeProtocolVersion peVersion) {
        if (javaId >= 0 && javaId < 256) {
            return javaBlockToPe(javaId, javaMeta, peVersion);
        }
        MappedState override = javaToPeItems.get(javaId);
        if (override != null) {
            return override;
        }
        if (javaId >= 256 && javaId <= 431) {
            return new MappedState(javaId, javaMeta, false);
        }
        return new MappedState(1, 0, true);
    }

    public MappedState modernNameToJava(String blockName, int fallbackMeta) {
        if (blockName == null || blockName.isEmpty()) {
            return new MappedState(1, 0, true);
        }
        String normalized = blockName.startsWith("minecraft:") ? blockName : "minecraft:" + blockName;
        MappedState hit = modernNameToJava.get(normalized);
        if (hit != null) {
            return hit;
        }
        return new MappedState(1, fallbackMeta & 0x0F, true);
    }

    public Map<String, MappedState> getModernNameMap() {
        return Collections.unmodifiableMap(modernNameToJava);
    }
}
