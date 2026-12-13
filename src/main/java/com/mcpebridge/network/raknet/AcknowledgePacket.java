package com.mcpebridge.network.raknet;

import io.netty.buffer.ByteBuf;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Encodes and decodes RakNet ACK (0xC0) and NACK (0xA0) range-compressed sequence records.
 */
public final class AcknowledgePacket {

    private AcknowledgePacket() {
    }

    public static List<Integer> decode(ByteBuf buf) {
        int recordCount = buf.readUnsignedShort();
        List<Integer> sequences = new ArrayList<>(recordCount);
        int safetyCap = 4096;
        for (int i = 0; i < recordCount && buf.isReadable() && sequences.size() < safetyCap; i++) {
            boolean isSingle = buf.readUnsignedByte() != 0;
            if (isSingle) {
                sequences.add(buf.readUnsignedMediumLE());
            } else {
                int start = buf.readUnsignedMediumLE();
                int end = buf.readUnsignedMediumLE();
                if (end - start > 512) {
                    end = start + 512;
                }
                for (int seq = start; seq <= end; seq++) {
                    sequences.add(seq);
                }
            }
        }
        return sequences;
    }

    public static void encode(ByteBuf out, int packetId, List<Integer> rawSequences) {
        out.writeByte(packetId);
        if (rawSequences.isEmpty()) {
            out.writeShort(0);
            return;
        }
        List<Integer> sorted = new ArrayList<>(rawSequences);
        Collections.sort(sorted);

        int recordCount = 0;
        int recordsStartIdx = out.writerIndex();
        out.writeShort(0); // placeholder for record count

        int start = sorted.get(0);
        int last = start;
        for (int i = 1; i < sorted.size(); i++) {
            int current = sorted.get(i);
            int diff = current - last;
            if (diff == 1) {
                last = current;
            } else if (diff > 1) {
                writeRecord(out, start, last);
                recordCount++;
                start = last = current;
            }
        }
        writeRecord(out, start, last);
        recordCount++;

        out.setShort(recordsStartIdx, recordCount);
    }

    private static void writeRecord(ByteBuf out, int start, int end) {
        if (start == end) {
            out.writeByte(1);
            out.writeMediumLE(start);
        } else {
            out.writeByte(0);
            out.writeMediumLE(start);
            out.writeMediumLE(end);
        }
    }
}
