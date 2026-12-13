package com.mcpebridge.chunk;

import com.mcpebridge.network.java.JavaVarIntCodec;
import com.mcpebridge.protocol.java.JavaPacketIds;
import com.mcpebridge.protocol.pe.PeNbtReader;
import com.mcpebridge.registry.BlockPaletteTranslator;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Full Chunk Data Extraction & Conversion Pipeline:
 * Converts MCPE 0.14.3 FullChunkDataPacket (0xBF) payloads in:
 *   - ORDER_COLUMNS (0): XZY column layout (32768 blocks + 16384 nibbles x3 + 256 height + 1024 biome ARGB)
 *   - ORDER_LAYERED (1): PocketMine 8x YZX 16x16x16 sections + 256 height + 1024 biome ARGB
 *   - ORDER_PALETTED_SECTIONS (2): Paletted sub-chunk sections (v0/v1/v8 bit-packed palette + light arrays)
 * into Java Edition 1.8.8 (Protocol 47) Chunk Data packet (0x21).
 */
public final class ChunkTranslator {

    public static final int ORDER_COLUMNS = 0;
    public static final int ORDER_LAYERED = 1;
    public static final int ORDER_PALETTED_SECTIONS = 2;

    private static final int SECTION_COUNT_PE = 8; // Y=0..127 in MCPE 0.14.3
    private static final int BLOCKS_PER_SECTION = 4096;
    private static final int NIBBLES_PER_SECTION = 2048;

    private final BlockPaletteTranslator blockTranslator;

    public ChunkTranslator(BlockPaletteTranslator blockTranslator) {
        this.blockTranslator = blockTranslator;
    }

    public record ConvertedChunk(
            int chunkX,
            int chunkZ,
            int primaryBitMask,
            int nonEmptySections,
            int fallbackBlocksMapped,
            ByteBuf javaPacketBuf,
            byte[][] sectionBlockIds,
            byte[][] sectionBlockMetas,
            List<Map<String, Object>> blockEntities
    ) {
        public ConvertedChunk(
                int chunkX,
                int chunkZ,
                int primaryBitMask,
                int nonEmptySections,
                int fallbackBlocksMapped,
                ByteBuf javaPacketBuf,
                byte[][] sectionBlockIds
        ) {
            this(chunkX, chunkZ, primaryBitMask, nonEmptySections, fallbackBlocksMapped,
                    javaPacketBuf, sectionBlockIds, new byte[SECTION_COUNT_PE][], Collections.emptyList());
        }
    }

    public ConvertedChunk translateFullChunk(
            ByteBufAllocator alloc,
            int chunkX,
            int chunkZ,
            int order,
            byte[] peData
    ) {
        byte[][] sectionIds = new byte[SECTION_COUNT_PE][];
        byte[][] sectionMeta = new byte[SECTION_COUNT_PE][];
        byte[][] sectionSkyLight = new byte[SECTION_COUNT_PE][];
        byte[][] sectionBlockLight = new byte[SECTION_COUNT_PE][];
        byte[] biomes = new byte[256];
        Arrays.fill(biomes, (byte) 1); // Plains default

        int fallbackCount = 0;
        List<Map<String, Object>> blockEntities = Collections.emptyList();

        if (order == ORDER_PALETTED_SECTIONS) {
            fallbackCount += decodePalettedSections(peData, sectionIds, sectionMeta, sectionSkyLight, sectionBlockLight, biomes);
        } else if (order == ORDER_LAYERED) {
            decodeLayeredChunk(peData, sectionIds, sectionMeta, sectionSkyLight, sectionBlockLight, biomes);
            if (peData.length > 83200) {
                blockEntities = PeNbtReader.readAllCompounds(peData, 83200);
            }
        } else {
            decodeColumnsChunk(peData, sectionIds, sectionMeta, sectionSkyLight, sectionBlockLight, biomes);
            if (peData.length > 83200) {
                blockEntities = PeNbtReader.readAllCompounds(peData, 83200);
            }
        }

        int primaryBitMask = 0;
        int nonEmptySections = 0;
        boolean[] sectionPopulated = new boolean[SECTION_COUNT_PE];
        for (int sy = 0; sy < SECTION_COUNT_PE; sy++) {
            if (sectionIds[sy] != null && !isAllAir(sectionIds[sy])) {
                sectionPopulated[sy] = true;
                primaryBitMask |= (1 << sy);
                nonEmptySections++;
            }
        }

        // Java 1.8.8 Chunk Data size per populated section:
        // 8192 bytes (uint16 LE block states) + 2048 bytes (block light) + 2048 bytes (sky light) = 12288 bytes + 256 biomes
        int chunkPayloadSize = nonEmptySections * 12288 + 256;
        ByteBuf out = alloc.buffer(32 + chunkPayloadSize);

        JavaVarIntCodec.writeVarInt(out, JavaPacketIds.PLAY_CB_CHUNK_DATA);
        out.writeInt(chunkX);
        out.writeInt(chunkZ);
        out.writeBoolean(true); // ground-up continuous
        out.writeShort(primaryBitMask);
        JavaVarIntCodec.writeVarInt(out, chunkPayloadSize);

        // 1. Write 8192-byte uint16 LE block state array per populated section
        for (int sy = 0; sy < SECTION_COUNT_PE; sy++) {
            if (!sectionPopulated[sy]) {
                continue;
            }
            byte[] ids = sectionIds[sy];
            byte[] meta = sectionMeta[sy];
            for (int idx = 0; idx < BLOCKS_PER_SECTION; idx++) {
                int peId = ids[idx] & 0xFF;
                int peMetaByte = meta[idx >> 1] & 0xFF;
                int peMeta = ((idx & 1) == 0) ? (peMetaByte & 0x0F) : ((peMetaByte >>> 4) & 0x0F);

                BlockPaletteTranslator.MappedState mapped = blockTranslator.peBlockToJava(peId, peMeta);
                if (mapped.fallbackUsed() && peId != 0) {
                    fallbackCount++;
                }
                int javaState = mapped.toJavaPacked();
                out.writeByte(javaState & 0xFF);
                out.writeByte((javaState >>> 8) & 0xFF);
            }
        }

        // 2. Write 2048-byte blockLight nibble arrays
        for (int sy = 0; sy < SECTION_COUNT_PE; sy++) {
            if (sectionPopulated[sy]) {
                if (sectionBlockLight[sy] != null) {
                    out.writeBytes(sectionBlockLight[sy], 0, NIBBLES_PER_SECTION);
                } else {
                    out.writeZero(NIBBLES_PER_SECTION);
                }
            }
        }

        // 3. Write 2048-byte skyLight nibble arrays (Overworld)
        for (int sy = 0; sy < SECTION_COUNT_PE; sy++) {
            if (sectionPopulated[sy]) {
                if (sectionSkyLight[sy] != null) {
                    out.writeBytes(sectionSkyLight[sy], 0, NIBBLES_PER_SECTION);
                } else {
                    byte[] fullSky = new byte[NIBBLES_PER_SECTION];
                    Arrays.fill(fullSky, (byte) 0xFF);
                    out.writeBytes(fullSky);
                }
            }
        }

        // 4. Write 256-byte Biome array (X + Z * 16)
        out.writeBytes(biomes, 0, 256);

        return new ConvertedChunk(
                chunkX,
                chunkZ,
                primaryBitMask,
                nonEmptySections,
                fallbackCount,
                out,
                sectionIds,
                sectionMeta,
                blockEntities
        );
    }

    /**
     * Decodes PocketMine-MP 0.14.3 ORDER_LAYERED (1):
     * 32768 blocks (8 sections x 4096 YZX) + 16384 meta + 16384 skyLight + 16384 blockLight
     * + 256 heightmap + 1024 biomeColors (ARGB int32 -> high byte is biome ID).
     */
    private void decodeLayeredChunk(
            byte[] data,
            byte[][] sectionIds,
            byte[][] sectionMeta,
            byte[][] sectionSkyLight,
            byte[][] sectionBlockLight,
            byte[] biomes
    ) {
        int minLen = 32768 + 16384 + 16384 + 16384;
        if (data.length < minLen) {
            return;
        }
        int cursor = 0;
        for (int sy = 0; sy < SECTION_COUNT_PE; sy++) {
            sectionIds[sy] = Arrays.copyOfRange(data, cursor, cursor + BLOCKS_PER_SECTION);
            cursor += BLOCKS_PER_SECTION;
        }
        for (int sy = 0; sy < SECTION_COUNT_PE; sy++) {
            sectionMeta[sy] = Arrays.copyOfRange(data, cursor, cursor + NIBBLES_PER_SECTION);
            cursor += NIBBLES_PER_SECTION;
        }
        for (int sy = 0; sy < SECTION_COUNT_PE; sy++) {
            sectionSkyLight[sy] = Arrays.copyOfRange(data, cursor, cursor + NIBBLES_PER_SECTION);
            cursor += NIBBLES_PER_SECTION;
        }
        for (int sy = 0; sy < SECTION_COUNT_PE; sy++) {
            sectionBlockLight[sy] = Arrays.copyOfRange(data, cursor, cursor + NIBBLES_PER_SECTION);
            cursor += NIBBLES_PER_SECTION;
        }
        // Skip 256-byte heightmap, extract biome IDs from 256 BE ARGB ints if present
        cursor += 256;
        extractBiomeColors(data, cursor, biomes);
    }

    /**
     * Decodes MCPE 0.14.3 ORDER_COLUMNS (0):
     * Column-major XZY layout: index = (x << 11) | (z << 7) | y.
     * Transposes directly into Java 1.8.8 YZX section arrays: (yLocal << 8) | (z << 4) | x.
     */
    private void decodeColumnsChunk(
            byte[] data,
            byte[][] sectionIds,
            byte[][] sectionMeta,
            byte[][] sectionSkyLight,
            byte[][] sectionBlockLight,
            byte[] biomes
    ) {
        if (data.length < 32768 + 16384 + 16384 + 16384) {
            return;
        }
        final int idsOff = 0;
        final int dataOff = 32768;
        final int skyOff = 32768 + 16384;
        final int lightOff = 32768 + 16384 + 16384;

        for (int sy = 0; sy < SECTION_COUNT_PE; sy++) {
            sectionIds[sy] = new byte[BLOCKS_PER_SECTION];
            sectionMeta[sy] = new byte[NIBBLES_PER_SECTION];
            sectionSkyLight[sy] = new byte[NIBBLES_PER_SECTION];
            sectionBlockLight[sy] = new byte[NIBBLES_PER_SECTION];
        }

        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                int colBlockBase = (x << 11) | (z << 7);
                int colNibbleBase = (x << 10) | (z << 6);

                for (int y = 0; y < 128; y++) {
                    int sy = y >>> 4;
                    int yl = y & 0x0F;
                    int yzxIdx = (yl << 8) | (z << 4) | x;

                    sectionIds[sy][yzxIdx] = data[idsOff + colBlockBase + y];

                    int srcNibbleIdx = colNibbleBase + (y >>> 1);
                    int srcShift = (y & 1) << 2;

                    int metaNib = (data[dataOff + srcNibbleIdx] >>> srcShift) & 0x0F;
                    int skyNib = (data[skyOff + srcNibbleIdx] >>> srcShift) & 0x0F;
                    int blockNib = (data[lightOff + srcNibbleIdx] >>> srcShift) & 0x0F;

                    int dstNibbleIdx = yzxIdx >>> 1;
                    int dstShift = (x & 1) << 2;
                    sectionMeta[sy][dstNibbleIdx] |= (byte) (metaNib << dstShift);
                    sectionSkyLight[sy][dstNibbleIdx] |= (byte) (skyNib << dstShift);
                    sectionBlockLight[sy][dstNibbleIdx] |= (byte) (blockNib << dstShift);
                }
            }
        }

        int biomeColorOffset = 32768 + 16384 + 16384 + 16384 + 256;
        extractBiomeColors(data, biomeColorOffset, biomes);
    }

    /**
     * Decodes palette-based sub-chunk sections (SubChunkVersion 1 / 8 style):
     * [sectionCount (1B)] -> per section:
     *   [version (1B)] [storageCount (1B, for v8)] [bitsPerBlock<<1 | 1 (1B)]
     *   [word-packed uint32 indices (4096 blocks)] [paletteLen (int32)] [UTF8 block names + meta]
     *   [skyLight 2048B] [blockLight 2048B]
     * Followed by 256B heightmap + 256B biome IDs.
     */
    private int decodePalettedSections(
            byte[] data,
            byte[][] sectionIds,
            byte[][] sectionMeta,
            byte[][] sectionSkyLight,
            byte[][] sectionBlockLight,
            byte[] biomes
    ) {
        if (data.length < 1) {
            return 0;
        }
        int pos = 0;
        int count = Math.min(SECTION_COUNT_PE, data[pos++] & 0xFF);
        int fallbacks = 0;

        for (int sy = 0; sy < count && pos < data.length; sy++) {
            int version = data[pos++] & 0xFF;
            if (version == 8 && pos < data.length) {
                pos++; // storageCount (use primary layer 0)
            }
            if (pos >= data.length) break;

            int header = data[pos++] & 0xFF;
            int bitsPerBlock = header >>> 1;
            if (bitsPerBlock <= 0) {
                continue;
            }
            int blocksPerWord = 32 / bitsPerBlock;
            int wordCount = (BLOCKS_PER_SECTION + blocksPerWord - 1) / blocksPerWord;
            int[] paletteIndices = new int[BLOCKS_PER_SECTION];

            for (int w = 0; w < wordCount && pos + 4 <= data.length; w++) {
                int word = (data[pos] & 0xFF)
                        | ((data[pos + 1] & 0xFF) << 8)
                        | ((data[pos + 2] & 0xFF) << 16)
                        | ((data[pos + 3] & 0xFF) << 24);
                pos += 4;
                int mask = (1 << bitsPerBlock) - 1;
                for (int b = 0; b < blocksPerWord; b++) {
                    int linear = w * blocksPerWord + b;
                    if (linear < BLOCKS_PER_SECTION) {
                        paletteIndices[linear] = (word >>> (b * bitsPerBlock)) & mask;
                    }
                }
            }

            if (pos + 4 > data.length) break;
            int paletteSize = ((data[pos] & 0xFF) << 24)
                    | ((data[pos + 1] & 0xFF) << 16)
                    | ((data[pos + 2] & 0xFF) << 8)
                    | (data[pos + 3] & 0xFF);
            pos += 4;

            BlockPaletteTranslator.MappedState[] palette = new BlockPaletteTranslator.MappedState[Math.max(1, paletteSize)];
            for (int p = 0; p < paletteSize && pos + 2 <= data.length; p++) {
                int nameLen = ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
                pos += 2;
                if (pos + nameLen + 1 > data.length) break;
                String name = new String(data, pos, nameLen, StandardCharsets.UTF_8);
                pos += nameLen;
                int meta = data[pos++] & 0x0F;
                palette[p] = blockTranslator.modernNameToJava(name, meta);
            }

            sectionIds[sy] = new byte[BLOCKS_PER_SECTION];
            sectionMeta[sy] = new byte[NIBBLES_PER_SECTION];

            // SubChunk paletted storage is XZY; transpose into Java YZX
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    for (int y = 0; y < 16; y++) {
                        int xzy = (x << 8) | (z << 4) | y;
                        int yzx = (y << 8) | (z << 4) | x;
                        int pIdx = paletteIndices[xzy];
                        BlockPaletteTranslator.MappedState state = (pIdx >= 0 && pIdx < palette.length && palette[pIdx] != null)
                                ? palette[pIdx]
                                : new BlockPaletteTranslator.MappedState(1, 0, true);
                        if (state.fallbackUsed()) {
                            fallbacks++;
                        }
                        sectionIds[sy][yzx] = (byte) (state.id() & 0xFF);
                        int nibIdx = yzx >>> 1;
                        int shift = (x & 1) << 2;
                        sectionMeta[sy][nibIdx] |= (byte) ((state.meta() & 0x0F) << shift);
                    }
                }
            }

            if (pos + NIBBLES_PER_SECTION <= data.length) {
                sectionSkyLight[sy] = Arrays.copyOfRange(data, pos, pos + NIBBLES_PER_SECTION);
                pos += NIBBLES_PER_SECTION;
            }
            if (pos + NIBBLES_PER_SECTION <= data.length) {
                sectionBlockLight[sy] = Arrays.copyOfRange(data, pos, pos + NIBBLES_PER_SECTION);
                pos += NIBBLES_PER_SECTION;
            }
        }

        // Skip 256B heightmap + read 256B biome array
        if (pos + 256 + 256 <= data.length) {
            pos += 256;
            System.arraycopy(data, pos, biomes, 0, 256);
        }
        return fallbacks;
    }

    private static void extractBiomeColors(byte[] data, int offset, byte[] outBiomes) {
        if (offset + 1024 > data.length) {
            return;
        }
        for (int i = 0; i < 256; i++) {
            int biomeId = data[offset + (i * 4)] & 0xFF;
            outBiomes[i] = (byte) (biomeId > 167 ? 1 : biomeId);
        }
    }

    private static boolean isAllAir(byte[] ids) {
        for (byte b : ids) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }
}
