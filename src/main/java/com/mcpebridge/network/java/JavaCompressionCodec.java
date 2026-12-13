package com.mcpebridge.network.java;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.ByteToMessageCodec;
import io.netty.handler.codec.DecoderException;

import java.util.List;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Handles Java 1.8.8 Set Compression (threshold-gated Zlib framing).
 * Thread-bound per Netty Channel so Deflater/Inflater instances are safely reused
 * without allocation churn or buffer leaks.
 */
public final class JavaCompressionCodec extends ByteToMessageCodec<ByteBuf> {

    private static final int MAX_UNCOMPRESSED_SIZE = 2 * 1024 * 1024;

    private int threshold = -1;
    private final Inflater inflater = new Inflater();
    private final Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION);
    private final byte[] scratch = new byte[8192];

    public void setThreshold(int threshold) {
        this.threshold = threshold;
    }

    public int getThreshold() {
        return threshold;
    }

    @Override
    protected void encode(ChannelHandlerContext ctx, ByteBuf msg, ByteBuf out) {
        if (threshold < 0) {
            out.writeBytes(msg);
            return;
        }
        int uncompressedLen = msg.readableBytes();
        if (uncompressedLen < threshold) {
            JavaVarIntCodec.writeVarInt(out, 0);
            out.writeBytes(msg);
            return;
        }

        byte[] input = new byte[uncompressedLen];
        msg.readBytes(input);
        JavaVarIntCodec.writeVarInt(out, uncompressedLen);

        deflater.reset();
        deflater.setInput(input);
        deflater.finish();
        while (!deflater.finished()) {
            int written = deflater.deflate(scratch);
            out.writeBytes(scratch, 0, written);
        }
    }

    @Override
    protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws DataFormatException {
        if (threshold < 0) {
            out.add(in.readRetainedSlice(in.readableBytes()));
            return;
        }
        int uncompressedLen = JavaVarIntCodec.readVarInt(in);
        if (uncompressedLen == 0) {
            out.add(in.readRetainedSlice(in.readableBytes()));
            return;
        }
        if (uncompressedLen < threshold || uncompressedLen > MAX_UNCOMPRESSED_SIZE) {
            throw new DecoderException("Invalid compressed packet length: " + uncompressedLen);
        }

        byte[] compressed = new byte[in.readableBytes()];
        in.readBytes(compressed);

        ByteBuf uncompressed = ctx.alloc().buffer(uncompressedLen);
        try {
            inflater.reset();
            inflater.setInput(compressed);
            byte[] output = new byte[uncompressedLen];
            int total = 0;
            while (!inflater.finished() && total < uncompressedLen) {
                int count = inflater.inflate(output, total, uncompressedLen - total);
                if (count == 0 && inflater.needsInput()) {
                    break;
                }
                total += count;
            }
            if (total != uncompressedLen) {
                throw new DecoderException("Zlib uncompressed length mismatch: expected " + uncompressedLen + ", got " + total);
            }
            uncompressed.writeBytes(output);
            out.add(uncompressed.retain());
        } finally {
            uncompressed.release();
        }
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) throws Exception {
        inflater.end();
        deflater.end();
        super.handlerRemoved(ctx);
    }
}
