package com.mcpebridge.network.java;

import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.CorruptedFrameException;

import java.nio.charset.StandardCharsets;

/**
 * Low-level Minecraft Java Edition 1.8.8 (Protocol 47) wire primitives:
 * VarInt, VarLong, UTF-8 String, and signed fixed-point position encoding.
 */
public final class JavaVarIntCodec {

    private JavaVarIntCodec() {
    }

    public static int readVarInt(ByteBuf buf) {
        int numRead = 0;
        int result = 0;
        byte read;
        do {
            if (!buf.isReadable()) {
                throw new CorruptedFrameException("Unexpected EOF while reading VarInt");
            }
            read = buf.readByte();
            int value = read & 0x7F;
            result |= (value << (7 * numRead));
            numRead++;
            if (numRead > 5) {
                throw new CorruptedFrameException("VarInt is wider than 5 bytes");
            }
        } while ((read & 0x80) != 0);
        return result;
    }

    public static void writeVarInt(ByteBuf buf, int value) {
        int v = value;
        while ((v & ~0x7F) != 0) {
            buf.writeByte((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        buf.writeByte(v);
    }

    public static int varIntSize(int value) {
        int size = 0;
        int v = value;
        do {
            v >>>= 7;
            size++;
        } while (v != 0);
        return size;
    }

    public static String readString(ByteBuf buf, int maxLength) {
        int byteLen = readVarInt(buf);
        if (byteLen < 0 || byteLen > maxLength * 4) {
            throw new CorruptedFrameException("String byte length out of bounds: " + byteLen);
        }
        if (buf.readableBytes() < byteLen) {
            throw new CorruptedFrameException("Insufficient bytes for string of length " + byteLen);
        }
        byte[] bytes = new byte[byteLen];
        buf.readBytes(bytes);
        String str = new String(bytes, StandardCharsets.UTF_8);
        if (str.length() > maxLength) {
            throw new CorruptedFrameException("String character length exceeded max: " + maxLength);
        }
        return str;
    }

    public static void writeString(ByteBuf buf, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        writeVarInt(buf, bytes.length);
        buf.writeBytes(bytes);
    }

    /**
     * Java 1.8.8 64-bit packed block position:
     * 26 bits X (signed), 12 bits Y (signed), 26 bits Z (signed).
     */
    public static long encodePosition(int x, int y, int z) {
        return (((long) x & 0x3FFFFFFL) << 38)
                | (((long) y & 0xFFFL) << 26)
                | ((long) z & 0x3FFFFFFL);
    }

    public static int[] decodePosition(long packed) {
        int x = (int) (packed >> 38);
        int y = (int) ((packed << 26) >> 52);
        int z = (int) ((packed << 38) >> 38);
        return new int[]{x, y, z};
    }
}
