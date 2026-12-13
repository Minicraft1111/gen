package com.mcpebridge.protocol.pe;

import com.mcpebridge.inventory.ItemStack;
import io.netty.buffer.ByteBuf;

import java.nio.charset.StandardCharsets;

/**
 * Decodes MCPE 0.14.3 Binary::writeMetadata blocks used by AddPlayerPacket (0x96),
 * AddEntityPacket (0x98), and SetEntityDataPacket (0xAD).
 */
public final class PeMetadata {

    public static final int ID_FLAGS = 0;
    public static final int ID_AIR = 1;
    public static final int ID_NAMETAG = 2;
    public static final int ID_SHOW_NAMETAG = 3;
    public static final int ID_SILENT = 4;
    public static final int ID_AGE = 14;
    public static final int ID_NO_AI = 15;
    public static final int ID_VARIANT = 16;

    private final Integer flags;
    private final String nametag;
    private final Boolean showNametag;
    private final Boolean noAi;
    private final Integer variant;
    private final Boolean baby;

    private PeMetadata(
            Integer flags,
            String nametag,
            Boolean showNametag,
            Boolean noAi,
            Integer variant,
            Boolean baby
    ) {
        this.flags = flags;
        this.nametag = nametag;
        this.showNametag = showNametag;
        this.noAi = noAi;
        this.variant = variant;
        this.baby = baby;
    }

    public static PeMetadata empty() {
        return new PeMetadata(null, null, null, null, null, null);
    }

    public Integer flags() {
        return flags;
    }

    public String nametag() {
        return nametag;
    }

    public Boolean showNametag() {
        return showNametag;
    }

    public Boolean noAi() {
        return noAi;
    }

    public Integer variant() {
        return variant;
    }

    public Boolean baby() {
        return baby;
    }

    public boolean isInvisible() {
        return flags != null && (flags & 0x20) != 0;
    }

    public static PeMetadata read(ByteBuf in) {
        if (in == null || !in.isReadable()) {
            return empty();
        }
        Integer flags = null;
        String nametag = null;
        Boolean showNametag = null;
        Boolean noAi = null;
        Integer variant = null;
        Boolean baby = null;

        while (in.isReadable()) {
            int header = in.readUnsignedByte();
            if (header == 0x7F) {
                break;
            }
            int type = (header >>> 5) & 0x07;
            int id = header & 0x1F;

            switch (type) {
                case 0 -> { // DATA_TYPE_BYTE
                    if (!in.isReadable()) return new PeMetadata(flags, nametag, showNametag, noAi, variant, baby);
                    int b = in.readUnsignedByte();
                    if (id == ID_FLAGS) {
                        flags = b;
                    } else if (id == ID_SHOW_NAMETAG) {
                        showNametag = (b != 0);
                    } else if (id == ID_NO_AI) {
                        noAi = (b != 0);
                    } else if (id == ID_AGE) {
                        baby = (b != 0);
                    } else if (id == ID_VARIANT) {
                        variant = b;
                    }
                }
                case 1 -> { // DATA_TYPE_SHORT (LE)
                    if (in.readableBytes() < 2) return new PeMetadata(flags, nametag, showNametag, noAi, variant, baby);
                    in.readShortLE();
                }
                case 2 -> { // DATA_TYPE_INT (LE)
                    if (in.readableBytes() < 4) return new PeMetadata(flags, nametag, showNametag, noAi, variant, baby);
                    int val = in.readIntLE();
                    if (id == ID_VARIANT) {
                        variant = val;
                    }
                }
                case 3 -> { // DATA_TYPE_FLOAT (LE)
                    if (in.readableBytes() < 4) return new PeMetadata(flags, nametag, showNametag, noAi, variant, baby);
                    in.readFloatLE();
                }
                case 4 -> { // DATA_TYPE_STRING (LE short len + UTF-8)
                    if (in.readableBytes() < 2) return new PeMetadata(flags, nametag, showNametag, noAi, variant, baby);
                    int len = in.readUnsignedShortLE();
                    if (len < 0 || len > in.readableBytes()) {
                        in.skipBytes(in.readableBytes());
                        return new PeMetadata(flags, nametag, showNametag, noAi, variant, baby);
                    }
                    byte[] bytes = new byte[len];
                    in.readBytes(bytes);
                    String str = new String(bytes, StandardCharsets.UTF_8);
                    if (id == ID_NAMETAG) {
                        nametag = str;
                    }
                }
                case 5 -> { // DATA_TYPE_SLOT (LE id/count/damage)
                    if (in.readableBytes() < 5) {
                        in.skipBytes(in.readableBytes());
                        return new PeMetadata(flags, nametag, showNametag, noAi, variant, baby);
                    }
                    in.readShortLE();
                    in.readByte();
                    in.readShortLE();
                }
                case 6 -> { // DATA_TYPE_POS (3x LE int)
                    if (in.readableBytes() < 12) {
                        in.skipBytes(in.readableBytes());
                        return new PeMetadata(flags, nametag, showNametag, noAi, variant, baby);
                    }
                    in.skipBytes(12);
                }
                case 7 -> { // DATA_TYPE_LONG (LE long)
                    if (in.readableBytes() < 8) {
                        in.skipBytes(in.readableBytes());
                        return new PeMetadata(flags, nametag, showNametag, noAi, variant, baby);
                    }
                    long l = in.readLongLE();
                    if (id == ID_FLAGS) {
                        flags = (int) l;
                    }
                }
                default -> {
                    in.skipBytes(in.readableBytes());
                    return new PeMetadata(flags, nametag, showNametag, noAi, variant, baby);
                }
            }
        }
        return new PeMetadata(flags, nametag, showNametag, noAi, variant, baby);
    }

    /**
     * Converts Java Slot NBT/damage safely when emitting PE metadata if needed.
     */
    public static int mapJavaFacingFromPeItemFrameMeta(int peMeta) {
        // PE ItemFrame block meta: 0=East (+X), 1=West (-X), 2=South (+Z), 3=North (-Z)
        // Java 1.8.8 SpawnObject(71) orientation: 0=South (+Z), 1=West (-X), 2=North (-Z), 3=East (+X)
        return switch (peMeta & 0x03) {
            case 0 -> 3; // East
            case 1 -> 1; // West
            case 2 -> 0; // South
            default -> 2; // North
        };
    }

    public static ItemStack normalizeItemFrameItem(ItemStack raw) {
        return raw == null ? ItemStack.EMPTY : raw;
    }
}
