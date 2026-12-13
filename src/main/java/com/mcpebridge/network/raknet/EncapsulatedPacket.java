package com.mcpebridge.network.raknet;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;

/**
 * Represents a single RakNet encapsulated frame inside DATA_PACKET_0..F.
 * Exact binary parity with raklib.protocol.EncapsulatedPacket.
 */
public final class EncapsulatedPacket {

    public int reliability = RakNetConstants.RELIABILITY_RELIABLE_ORDERED;
    public boolean hasSplit = false;
    public int messageIndex = -1;
    public int orderIndex = -1;
    public int orderChannel = 0;
    public int splitCount = 0;
    public int splitId = 0;
    public int splitIndex = 0;
    public byte[] payload = new byte[0];

    public static EncapsulatedPacket decode(ByteBuf buf) {
        EncapsulatedPacket pkt = new EncapsulatedPacket();
        int flags = buf.readUnsignedByte();
        pkt.reliability = (flags & 0b1110_0000) >>> 5;
        pkt.hasSplit = (flags & 0b0001_0000) != 0;

        int bitLength = buf.readUnsignedShort();
        int byteLength = (bitLength + 7) >>> 3;

        if (pkt.reliability > 0) {
            if (pkt.reliability >= 2 && pkt.reliability != 5) {
                pkt.messageIndex = buf.readUnsignedMediumLE();
            }
            if (pkt.reliability <= 4 && pkt.reliability != 2) {
                pkt.orderIndex = buf.readUnsignedMediumLE();
                pkt.orderChannel = buf.readUnsignedByte();
            }
        }

        if (pkt.hasSplit) {
            pkt.splitCount = buf.readInt();
            pkt.splitId = buf.readUnsignedShort();
            pkt.splitIndex = buf.readInt();
        }

        int readable = Math.min(byteLength, buf.readableBytes());
        pkt.payload = new byte[readable];
        buf.readBytes(pkt.payload);
        return pkt;
    }

    public void encode(ByteBuf out) {
        int flags = ((reliability & 0x07) << 5) | (hasSplit ? 0b0001_0000 : 0);
        out.writeByte(flags);
        out.writeShort(payload.length << 3);

        if (reliability > 0) {
            if (reliability >= 2 && reliability != 5) {
                out.writeMediumLE(messageIndex);
            }
            if (reliability <= 4 && reliability != 2) {
                out.writeMediumLE(orderIndex);
                out.writeByte(orderChannel);
            }
        }

        if (hasSplit) {
            out.writeInt(splitCount);
            out.writeShort(splitId);
            out.writeInt(splitIndex);
        }

        out.writeBytes(payload);
    }

    public int encodedSize() {
        int size = 3 + payload.length;
        if (reliability > 0) {
            if (reliability >= 2 && reliability != 5) {
                size += 3;
            }
            if (reliability <= 4 && reliability != 2) {
                size += 4;
            }
        }
        if (hasSplit) {
            size += 10;
        }
        return size;
    }

    public ByteBuf payloadAsBuf() {
        return Unpooled.wrappedBuffer(payload);
    }
}
