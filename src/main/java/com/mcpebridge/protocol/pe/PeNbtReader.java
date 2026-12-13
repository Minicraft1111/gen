package com.mcpebridge.protocol.pe;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Safe Little-Endian NBT reader for MCPE 0.14.3 BlockEntityData (0xBD),
 * FullChunkData trailing TileEntities (ItemFrame / Sign), and Filled Map ItemStack tags (map_uuid).
 */
public final class PeNbtReader {

    private PeNbtReader() {
    }

    public static Map<String, Object> readSingleCompound(byte[] nbtBytes) {
        if (nbtBytes == null || nbtBytes.length < 3) {
            return Collections.emptyMap();
        }
        ByteBuf buf = Unpooled.wrappedBuffer(nbtBytes);
        try {
            return readNamedCompound(buf);
        } catch (Exception ignored) {
            return Collections.emptyMap();
        } finally {
            buf.release();
        }
    }

    public static Map<String, Object> readNamedCompound(ByteBuf buf) {
        if (buf == null || !buf.isReadable()) {
            return Collections.emptyMap();
        }
        int rootType = buf.readUnsignedByte();
        if (rootType != 10) {
            return Collections.emptyMap();
        }
        readNbtString(buf); // root compound name (usually empty)
        return readCompoundBody(buf, 0);
    }

    public static List<Map<String, Object>> readAllCompounds(byte[] data, int offset) {
        if (data == null || offset < 0 || offset >= data.length) {
            return Collections.emptyList();
        }
        int startOffset = advancePastExtraDataHeader(data, offset);
        if (startOffset >= data.length) {
            return Collections.emptyList();
        }
        ByteBuf buf = Unpooled.wrappedBuffer(data, startOffset, data.length - startOffset);
        List<Map<String, Object>> out = new ArrayList<>();
        try {
            while (buf.readableBytes() >= 3) {
                int before = buf.readerIndex();
                Map<String, Object> tag = readNamedCompound(buf);
                if (tag.isEmpty() && buf.readerIndex() <= before + 1) {
                    break;
                }
                if (!tag.isEmpty()) {
                    out.add(tag);
                }
            }
        } catch (Exception ignored) {
            // Stop cleanly on truncated trailing bytes
        } finally {
            buf.release();
        }
        return out;
    }

    private static int advancePastExtraDataHeader(byte[] data, int offset) {
        if (offset >= data.length) {
            return offset;
        }
        if ((data[offset] & 0xFF) == 10 && isLikelyRootCompoundAt(data, offset)) {
            return offset;
        }
        // PocketMine / Genisys FullChunkData writes 4-byte extraData count (often 0) before TileEntity NBT
        if (offset + 4 <= data.length) {
            int beCount = ((data[offset] & 0xFF) << 24)
                    | ((data[offset + 1] & 0xFF) << 16)
                    | ((data[offset + 2] & 0xFF) << 8)
                    | (data[offset + 3] & 0xFF);
            int leCount = (data[offset] & 0xFF)
                    | ((data[offset + 1] & 0xFF) << 8)
                    | ((data[offset + 2] & 0xFF) << 16)
                    | ((data[offset + 3] & 0xFF) << 24);
            if (beCount == 0 && offset + 4 < data.length && isLikelyRootCompoundAt(data, offset + 4)) {
                return offset + 4;
            }
            if (beCount > 0 && beCount <= 4096) {
                int cand6 = offset + 4 + beCount * 6;
                if (isLikelyRootCompoundAt(data, cand6)) {
                    return cand6;
                }
                int cand8 = offset + 4 + beCount * 8;
                if (isLikelyRootCompoundAt(data, cand8)) {
                    return cand8;
                }
            }
            if (leCount > 0 && leCount <= 4096) {
                int cand6 = offset + 4 + leCount * 6;
                if (isLikelyRootCompoundAt(data, cand6)) {
                    return cand6;
                }
                int cand8 = offset + 4 + leCount * 8;
                if (isLikelyRootCompoundAt(data, cand8)) {
                    return cand8;
                }
            }
        }
        int limit = Math.min(data.length - 3, offset + 64);
        for (int pos = offset; pos <= limit; pos++) {
            if (isLikelyRootCompoundAt(data, pos)) {
                return pos;
            }
        }
        return offset;
    }

    private static boolean isLikelyRootCompoundAt(byte[] data, int pos) {
        if (pos < 0 || pos + 3 >= data.length) {
            return false;
        }
        if ((data[pos] & 0xFF) != 10) {
            return false;
        }
        int nameLen = (data[pos + 1] & 0xFF) | ((data[pos + 2] & 0xFF) << 8);
        if (nameLen == 0) {
            int firstTagType = data[pos + 3] & 0xFF;
            return firstTagType >= 1 && firstTagType <= 11;
        }
        return nameLen <= 32 && pos + 3 + nameLen < data.length;
    }

    public static long extractMapUuid(byte[] itemNbtBytes, int fallbackDamage) {
        if (itemNbtBytes == null || itemNbtBytes.length < 3) {
            return fallbackDamage;
        }
        Map<String, Object> root = readSingleCompound(itemNbtBytes);
        Object raw = root.get("map_uuid");
        if (raw == null) {
            raw = root.get("map_id");
        }
        if (raw instanceof Number n) {
            return n.longValue();
        }
        if (raw instanceof String s) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
                return fallbackDamage;
            }
        }
        return fallbackDamage;
    }

    public static String getString(Map<String, Object> map, String key, String def) {
        if (map == null) return def;
        Object v = map.get(key);
        return v != null ? String.valueOf(v) : def;
    }

    public static int getInt(Map<String, Object> map, String key, int def) {
        if (map == null) return def;
        Object v = map.get(key);
        if (v instanceof Number n) {
            return n.intValue();
        }
        if (v instanceof String s) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return def;
            }
        }
        return def;
    }

    public static long getLong(Map<String, Object> map, String key, long def) {
        if (map == null) return def;
        Object v = map.get(key);
        if (v instanceof Number n) {
            return n.longValue();
        }
        if (v instanceof String s) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
                return def;
            }
        }
        return def;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> getCompound(Map<String, Object> map, String key) {
        if (map == null) return Collections.emptyMap();
        Object v = map.get(key);
        if (v instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        return Collections.emptyMap();
    }

    private static Map<String, Object> readCompoundBody(ByteBuf buf, int depth) {
        if (depth > 16) {
            return Collections.emptyMap();
        }
        Map<String, Object> map = new LinkedHashMap<>();
        while (buf.isReadable()) {
            int type = buf.readUnsignedByte();
            if (type == 0) { // TAG_End
                break;
            }
            String name = readNbtString(buf);
            Object val = readTagValue(buf, type, depth + 1);
            map.put(name, val);
        }
        return map;
    }

    private static Object readTagValue(ByteBuf buf, int type, int depth) {
        return switch (type) {
            case 1 -> buf.isReadable() ? buf.readByte() : (byte) 0;
            case 2 -> buf.readableBytes() >= 2 ? buf.readShortLE() : (short) 0;
            case 3 -> buf.readableBytes() >= 4 ? buf.readIntLE() : 0;
            case 4 -> buf.readableBytes() >= 8 ? buf.readLongLE() : 0L;
            case 5 -> buf.readableBytes() >= 4 ? buf.readFloatLE() : 0.0f;
            case 6 -> buf.readableBytes() >= 8 ? buf.readDoubleLE() : 0.0;
            case 7 -> {
                if (buf.readableBytes() < 4) yield new byte[0];
                int len = Math.max(0, Math.min(buf.readableBytes(), buf.readIntLE()));
                byte[] b = new byte[len];
                buf.readBytes(b);
                yield b;
            }
            case 8 -> readNbtString(buf);
            case 9 -> {
                if (buf.readableBytes() < 5) yield Collections.emptyList();
                int elemType = buf.readUnsignedByte();
                int count = Math.max(0, Math.min(1024, buf.readIntLE()));
                List<Object> list = new ArrayList<>(count);
                for (int i = 0; i < count && buf.isReadable(); i++) {
                    list.add(readTagValue(buf, elemType, depth + 1));
                }
                yield list;
            }
            case 10 -> readCompoundBody(buf, depth);
            case 11 -> {
                if (buf.readableBytes() < 4) yield new int[0];
                int count = Math.max(0, Math.min(buf.readableBytes() / 4, buf.readIntLE()));
                int[] arr = new int[count];
                for (int i = 0; i < count; i++) {
                    arr[i] = buf.readIntLE();
                }
                yield arr;
            }
            default -> null;
        };
    }

    private static String readNbtString(ByteBuf buf) {
        if (buf.readableBytes() < 2) {
            return "";
        }
        int len = buf.readUnsignedShortLE();
        if (len <= 0 || buf.readableBytes() < len) {
            if (len > 0) {
                buf.skipBytes(buf.readableBytes());
            }
            return "";
        }
        byte[] bytes = new byte[len];
        buf.readBytes(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
