package com.mcpebridge.network.java;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.handler.codec.CorruptedFrameException;

import java.util.List;

/**
 * Decodes VarInt length-prefixed Minecraft Java 1.8.8 frames cleanly
 * without leaking sliced buffers or blocking on partial TCP segments.
 */
public final class JavaPacketFrameDecoder extends ByteToMessageDecoder {

    private static final int MAX_FRAME_LENGTH = 2 * 1024 * 1024;

    @Override
    protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
        in.markReaderIndex();
        final byte[] lengthBytes = new byte[3];
        for (int i = 0; i < lengthBytes.length; i++) {
            if (!in.isReadable()) {
                in.resetReaderIndex();
                return;
            }
            lengthBytes[i] = in.readByte();
            if (lengthBytes[i] >= 0) {
                int length = readThreeByteVarInt(lengthBytes, i + 1);
                if (length < 0 || length > MAX_FRAME_LENGTH) {
                    throw new CorruptedFrameException("Invalid Java packet frame length: " + length);
                }
                if (in.readableBytes() < length) {
                    in.resetReaderIndex();
                    return;
                }
                out.add(in.readRetainedSlice(length));
                return;
            }
        }
        throw new CorruptedFrameException("Packet length VarInt exceeds 3 bytes");
    }

    private static int readThreeByteVarInt(byte[] buf, int count) {
        int value = 0;
        for (int i = 0; i < count; i++) {
            value |= (buf[i] & 0x7F) << (7 * i);
        }
        return value;
    }
}
