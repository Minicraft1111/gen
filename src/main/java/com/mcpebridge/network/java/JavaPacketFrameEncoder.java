package com.mcpebridge.network.java;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.MessageToByteEncoder;

/**
 * Prepends the VarInt frame length header to outbound Java 1.8.8 packets.
 */
public final class JavaPacketFrameEncoder extends MessageToByteEncoder<ByteBuf> {

    @Override
    protected void encode(ChannelHandlerContext ctx, ByteBuf msg, ByteBuf out) {
        int bodyLen = msg.readableBytes();
        int headerLen = JavaVarIntCodec.varIntSize(bodyLen);
        out.ensureWritable(headerLen + bodyLen);
        JavaVarIntCodec.writeVarInt(out, bodyLen);
        out.writeBytes(msg, msg.readerIndex(), bodyLen);
    }
}
