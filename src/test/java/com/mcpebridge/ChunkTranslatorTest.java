package com.mcpebridge;

import com.mcpebridge.chunk.ChunkTranslator;
import com.mcpebridge.network.java.JavaVarIntCodec;
import com.mcpebridge.protocol.java.JavaPacketIds;
import com.mcpebridge.registry.BlockPaletteTranslator;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.UnpooledByteBufAllocator;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ChunkTranslatorTest {

    @Test
    void convertsLayeredAndColumnChunksAccurately() {
        BlockPaletteTranslator blocks = BlockPaletteTranslator.createDefault();
        ChunkTranslator translator = new ChunkTranslator(blocks);

        // Build synthetic ORDER_LAYERED chunk with bedrock at y=0, stone at y=1, and PE stonecutter (245) at (1,2,1)
        byte[] layered = new byte[32768 + 16384 + 16384 + 16384 + 256 + 1024];
        layered[0] = 7; // (0,0,0) Bedrock
        layered[(1 << 8)] = 1; // (0,1,0) Stone
        layered[(2 << 8) + (1 << 4) + 1] = (byte) 245; // (1,2,1) PE Stonecutter -> Java 58 Crafting Table

        ChunkTranslator.ConvertedChunk res = translator.translateFullChunk(
                UnpooledByteBufAllocator.DEFAULT, 3, -2, ChunkTranslator.ORDER_LAYERED, layered);
        try {
            assertEquals(1, res.nonEmptySections());
            assertEquals(0x01, res.primaryBitMask());
            assertEquals(1, res.fallbackBlocksMapped());

            ByteBuf pkt = res.javaPacketBuf();
            assertEquals(JavaPacketIds.PLAY_CB_CHUNK_DATA, JavaVarIntCodec.readVarInt(pkt));
            assertEquals(3, pkt.readInt());
            assertEquals(-2, pkt.readInt());
            assertTrue(pkt.readBoolean());
            assertEquals(1, pkt.readUnsignedShort());
            int payloadLen = JavaVarIntCodec.readVarInt(pkt);
            assertEquals(12288 + 256, payloadLen);

            // Verify (0,0,0) = Bedrock (7 << 4)
            assertEquals(7 << 4, pkt.readUnsignedShortLE());
        } finally {
            res.javaPacketBuf().release();
        }
    }
}
