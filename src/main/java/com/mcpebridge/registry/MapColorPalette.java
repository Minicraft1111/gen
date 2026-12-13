package com.mcpebridge.registry;

/**
 * Quantizes 32-bit MCPE 0.14.3 map pixel colors (RGBA / ABGR) into Java Edition 1.8.8
 * MapPalette color indices (4..143 + transparent 0) using an O(1) 5-bit-per-channel LUT.
 */
public final class MapColorPalette {

    private static final int[] BASE_MAP_COLORS = {
            0x000000, // 0: Transparent
            0x7FB238, // 1: Grass
            0xF7E9A3, // 2: Sand
            0xC7C7C7, // 3: Cloth
            0xFF0000, // 4: TNT / Red
            0xA0A0FF, // 5: Ice
            0xA7A7A7, // 6: Iron
            0x007C00, // 7: Foliage
            0xFFFFFF, // 8: Snow
            0xA4A8B8, // 9: Clay
            0x976D4D, // 10: Dirt
            0x707070, // 11: Stone
            0x4040FF, // 12: Water
            0x8F7748, // 13: Wood
            0xFFFCF5, // 14: Quartz
            0xD87F33, // 15: Orange
            0xB24CD8, // 16: Magenta
            0x6699D8, // 17: Light Blue
            0xE5E533, // 18: Yellow
            0x7FCC19, // 19: Lime
            0xF27FA5, // 20: Pink
            0x4C4C4C, // 21: Gray
            0x999999, // 22: Silver
            0x4C7F99, // 23: Cyan
            0x7F3FB2, // 24: Purple
            0x334CB2, // 25: Blue
            0x664C33, // 26: Brown
            0x667F33, // 27: Green
            0x993333, // 28: Red
            0x191919, // 29: Black
            0xFAEE4D, // 30: Gold
            0x5CDBD5, // 31: Diamond
            0x4A80FF, // 32: Lapis
            0x00D93A, // 33: Emerald
            0x815631, // 34: Podzol
            0x700200  // 35: Netherrack
    };

    private static final int[] SHADE_MULTIPLIERS = {180, 220, 255, 135};
    private static final int[] PALETTE_RGB = new int[BASE_MAP_COLORS.length * 4];
    private static final byte[] RGB555_LUT = new byte[32 * 32 * 32];

    static {
        for (int base = 1; base < BASE_MAP_COLORS.length; base++) {
            int rgb = BASE_MAP_COLORS[base];
            int br = (rgb >>> 16) & 0xFF;
            int bg = (rgb >>> 8) & 0xFF;
            int bb = rgb & 0xFF;
            for (int shade = 0; shade < 4; shade++) {
                int mul = SHADE_MULTIPLIERS[shade];
                int r = (br * mul) / 255;
                int g = (bg * mul) / 255;
                int b = (bb * mul) / 255;
                PALETTE_RGB[(base << 2) | shade] = (r << 16) | (g << 8) | b;
            }
        }
        for (int r5 = 0; r5 < 32; r5++) {
            int r = (r5 << 3) | (r5 >>> 2);
            for (int g5 = 0; g5 < 32; g5++) {
                int g = (g5 << 3) | (g5 >>> 2);
                for (int b5 = 0; b5 < 32; b5++) {
                    int b = (b5 << 3) | (b5 >>> 2);
                    RGB555_LUT[(r5 << 10) | (g5 << 5) | b5] = (byte) findNearestPaletteIndex(r, g, b);
                }
            }
        }
    }

    private MapColorPalette() {
    }

    public static byte matchRgb(int r, int g, int b, int a) {
        if ((a & 0xFF) < 128) {
            return 0;
        }
        int r5 = (r & 0xFF) >>> 3;
        int g5 = (g & 0xFF) >>> 3;
        int b5 = (b & 0xFF) >>> 3;
        return RGB555_LUT[(r5 << 10) | (g5 << 5) | b5];
    }

    /**
     * Converts raw 4-byte-per-pixel MCPE ClientboundMapItemData color bytes into Java 1.8.8 map bytes.
     * Auto-detects [R,G,B,A] (PocketMine writeLInt(toABGR) / RGBA) vs [A,B,G,R] (BE toABGR) using alpha distribution.
     */
    public static byte[] convertPePixelsToJava(byte[] rawPixels, int width, int height) {
        int pixelCount = Math.max(0, width * height);
        byte[] out = new byte[pixelCount];
        if (rawPixels == null || rawPixels.length < pixelCount * 4 || pixelCount == 0) {
            return out;
        }

        int alphaAt3Score = 0;
        int alphaAt0Score = 0;
        boolean anyAlphaAt0 = false;
        boolean anyAlphaAt3 = false;
        boolean anyColor = false;
        int step = Math.max(1, pixelCount / 128);
        for (int i = 0; i < pixelCount; i += step) {
            int off = i * 4;
            int b0 = rawPixels[off] & 0xFF;
            int b1 = rawPixels[off + 1] & 0xFF;
            int b2 = rawPixels[off + 2] & 0xFF;
            int b3 = rawPixels[off + 3] & 0xFF;
            if (b3 >= 240 && b0 < 240) alphaAt3Score++;
            if (b0 >= 240 && b3 < 240) alphaAt0Score++;
            if (b0 > 0) anyAlphaAt0 = true;
            if (b3 > 0) anyAlphaAt3 = true;
            if ((b0 | b1 | b2 | b3) != 0) anyColor = true;
        }
        // Full scan for alpha if sample didn't catch non-zero alpha
        if ((!anyAlphaAt0 || !anyAlphaAt3) && anyColor) {
            for (int i = 0; i < pixelCount; i++) {
                int off = i * 4;
                if ((rawPixels[off] & 0xFF) != 0) anyAlphaAt0 = true;
                if ((rawPixels[off + 3] & 0xFF) != 0) anyAlphaAt3 = true;
                if (anyAlphaAt0 && anyAlphaAt3) break;
            }
        }
        boolean bigEndianAbgr = alphaAt0Score > alphaAt3Score;
        boolean forceOpaqueOnZeroAlpha = anyColor && (bigEndianAbgr ? !anyAlphaAt0 : !anyAlphaAt3);

        for (int i = 0; i < pixelCount; i++) {
            int off = i * 4;
            int r, g, b, a;
            if (bigEndianAbgr) {
                a = rawPixels[off] & 0xFF;
                b = rawPixels[off + 1] & 0xFF;
                g = rawPixels[off + 2] & 0xFF;
                r = rawPixels[off + 3] & 0xFF;
            } else {
                r = rawPixels[off] & 0xFF;
                g = rawPixels[off + 1] & 0xFF;
                b = rawPixels[off + 2] & 0xFF;
                a = rawPixels[off + 3] & 0xFF;
            }
            if (forceOpaqueOnZeroAlpha && (r != 0 || g != 0 || b != 0)) {
                a = 255;
            }
            out[i] = matchRgb(r, g, b, a);
        }
        return out;
    }

    private static int findNearestPaletteIndex(int r, int g, int b) {
        int bestIdx = 4;
        long bestDist = Long.MAX_VALUE;
        for (int idx = 4; idx < PALETTE_RGB.length; idx++) {
            int p = PALETTE_RGB[idx];
            int pr = (p >>> 16) & 0xFF;
            int pg = (p >>> 8) & 0xFF;
            int pb = p & 0xFF;
            int rMean = (r + pr) >>> 1;
            long dr = r - pr;
            long dg = g - pg;
            long db = b - pb;
            long dist = ((512 + rMean) * dr * dr >> 8) + 4 * dg * dg + ((767 - rMean) * db * db >> 8);
            if (dist < bestDist) {
                bestDist = dist;
                bestIdx = idx;
            }
        }
        return bestIdx;
    }
}
