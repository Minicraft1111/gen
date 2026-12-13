package com.mcpebridge.inventory;

import com.mcpebridge.registry.BlockPaletteTranslator;
import io.netty.buffer.ByteBuf;

import java.util.Arrays;
import java.util.Objects;

/**
 * Cross-edition ItemStack supporting Java 1.8.8 (Big-Endian NBT)
 * and MCPE 0.14.3 p70 (Little-Endian NBT, 0-based empty ID) serialization
 * plus metadata/NBT normalization.
 */
public final class ItemStack {

    public static final ItemStack EMPTY = new ItemStack(0, 0, 0, new byte[0], new byte[0]);
    private static final byte[] NO_NBT = new byte[0];

    private final int id;
    private final int count;
    private final int damage;
    private final byte[] nbtData;
    private final byte[] preservedPeNbt;

    public ItemStack(int id, int count, int damage, byte[] nbtData) {
        this(id, count, damage, nbtData, NO_NBT);
    }

    public ItemStack(int id, int count, int damage, byte[] nbtData, byte[] preservedPeNbt) {
        if (id <= 0 || count <= 0) {
            this.id = 0;
            this.count = 0;
            this.damage = 0;
            this.nbtData = NO_NBT;
            this.preservedPeNbt = NO_NBT;
        } else {
            this.id = id;
            this.count = Math.min(64, count);
            this.damage = damage;
            this.nbtData = nbtData == null ? NO_NBT : nbtData;
            this.preservedPeNbt = preservedPeNbt == null ? NO_NBT : preservedPeNbt;
        }
    }

    public static ItemStack of(int id, int count, int damage) {
        return new ItemStack(id, count, damage, NO_NBT, NO_NBT);
    }

    public boolean isEmpty() {
        return id <= 0 || count <= 0;
    }

    public int id() {
        return id;
    }

    public int count() {
        return count;
    }

    public int damage() {
        return damage;
    }

    public byte[] nbtData() {
        return nbtData;
    }

    public byte[] preservedPeNbt() {
        return preservedPeNbt;
    }

    public ItemStack withCount(int newCount) {
        return newCount <= 0 ? EMPTY : new ItemStack(id, newCount, damage, nbtData, preservedPeNbt);
    }

    /**
     * Strips Java-only Big-Endian NBT tags when forwarding to MCPE 0.14.x–0.15.10, while restoring
     * original Little-Endian PE NBT bytes captured during toJavaCompatible when applicable.
     */
    public ItemStack toPeCompatible(BlockPaletteTranslator translator) {
        return toPeCompatible(translator, com.mcpebridge.protocol.pe.PeProtocolVersion.MCPE_0_14);
    }

    public ItemStack toPeCompatible(
            BlockPaletteTranslator translator,
            com.mcpebridge.protocol.pe.PeProtocolVersion peVersion
    ) {
        if (isEmpty()) {
            return EMPTY;
        }
        BlockPaletteTranslator.MappedState mapped = translator.javaItemToPe(id, damage, peVersion);
        int normalizedDamage = (damage == -1 || damage == 32767) ? 0 : mapped.meta();
        byte[] peNbt = (!mapped.fallbackUsed() && preservedPeNbt.length > 0) ? preservedPeNbt : NO_NBT;
        return new ItemStack(mapped.id(), count, normalizedDamage, peNbt, peNbt);
    }

    public ItemStack toJavaCompatible(BlockPaletteTranslator translator) {
        if (isEmpty()) {
            return EMPTY;
        }
        BlockPaletteTranslator.MappedState mapped = translator.peItemToJava(id, damage);
        int normalizedDamage = (damage < 0 || damage == 32767) ? 0 : mapped.meta();
        byte[] capturedPeNbt = (!mapped.fallbackUsed() && nbtData.length > 0) ? nbtData : NO_NBT;
        return new ItemStack(mapped.id(), count, normalizedDamage, NO_NBT, capturedPeNbt);
    }

    public boolean stacksWith(ItemStack other) {
        if (this.isEmpty() || other.isEmpty()) {
            return false;
        }
        return this.id == other.id
                && this.damage == other.damage
                && Arrays.equals(this.nbtData, other.nbtData)
                && Arrays.equals(this.preservedPeNbt, other.preservedPeNbt);
    }

    public boolean matchesIngredient(ItemStack ingredient) {
        if (this.isEmpty() && ingredient.isEmpty()) {
            return true;
        }
        if (this.isEmpty() || ingredient.isEmpty()) {
            return false;
        }
        if (this.id != ingredient.id) {
            return false;
        }
        return ingredient.damage == -1 || ingredient.damage == 32767 || this.damage == ingredient.damage;
    }

    public static void writeJavaSlot(ByteBuf out, ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            out.writeShort(-1);
            return;
        }
        int safeId = BlockPaletteTranslator.isValidJava188ItemId(stack.id) ? stack.id : 1;
        int safeDamage = (safeId == stack.id) ? stack.damage : 0;
        byte[] safeNbt = (safeId == stack.id) ? stack.nbtData : NO_NBT;
        out.writeShort(safeId);
        out.writeByte(stack.count);
        out.writeShort(safeDamage);
        if (safeNbt.length == 0) {
            out.writeByte(0); // TAG_End (no NBT)
        } else {
            out.writeBytes(safeNbt);
        }
    }

    public static ItemStack readJavaSlot(ByteBuf in) {
        short id = in.readShort();
        if (id < 0) {
            return EMPTY;
        }
        int count = in.readUnsignedByte();
        int damage = in.readShort();
        byte tagType = in.readByte();
        byte[] nbt = new byte[0];
        if (tagType != 0) {
            int startIdx = in.readerIndex();
            skipNbtPayload(in, tagType, true);
            int nbtPayloadLen = in.readerIndex() - startIdx;
            if (nbtPayloadLen > 0) {
                nbt = new byte[1 + nbtPayloadLen];
                nbt[0] = tagType;
                in.getBytes(startIdx, nbt, 1, nbtPayloadLen);
            }
        }
        return new ItemStack(id, count, damage, nbt);
    }

    private static void skipNbtPayload(ByteBuf in, byte tagType, boolean readName) {
        if (tagType == 0) {
            return;
        }
        if (readName && in.readableBytes() >= 2) {
            int nameLen = in.readUnsignedShort();
            if (nameLen > 0 && in.readableBytes() >= nameLen) {
                in.skipBytes(nameLen);
            }
        }
        switch (tagType) {
            case 1 -> in.skipBytes(Math.min(1, in.readableBytes()));
            case 2 -> in.skipBytes(Math.min(2, in.readableBytes()));
            case 3 -> in.skipBytes(Math.min(4, in.readableBytes()));
            case 4 -> in.skipBytes(Math.min(8, in.readableBytes()));
            case 5 -> in.skipBytes(Math.min(4, in.readableBytes()));
            case 6 -> in.skipBytes(Math.min(8, in.readableBytes()));
            case 7 -> {
                if (in.readableBytes() >= 4) {
                    int len = Math.max(0, in.readInt());
                    in.skipBytes(Math.min(len, in.readableBytes()));
                }
            }
            case 8 -> {
                if (in.readableBytes() >= 2) {
                    int len = in.readUnsignedShort();
                    in.skipBytes(Math.min(len, in.readableBytes()));
                }
            }
            case 9 -> {
                if (in.readableBytes() >= 5) {
                    byte elemType = in.readByte();
                    int count = Math.max(0, in.readInt());
                    for (int i = 0; i < count && in.isReadable(); i++) {
                        skipNbtPayload(in, elemType, false);
                    }
                }
            }
            case 10 -> {
                while (in.isReadable()) {
                    byte childType = in.readByte();
                    if (childType == 0) {
                        break;
                    }
                    skipNbtPayload(in, childType, true);
                }
            }
            case 11 -> {
                if (in.readableBytes() >= 4) {
                    int len = Math.max(0, in.readInt());
                    in.skipBytes(Math.min(len * 4, in.readableBytes()));
                }
            }
            case 12 -> {
                if (in.readableBytes() >= 4) {
                    int len = Math.max(0, in.readInt());
                    in.skipBytes(Math.min(len * 8, in.readableBytes()));
                }
            }
            default -> {
                // Unknown NBT tag; stop safely
            }
        }
    }

    public static void writePeSlot(ByteBuf out, ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            out.writeShort(0);
            return;
        }
        out.writeShort(stack.id);
        out.writeByte(stack.count);
        out.writeShort(stack.damage);
        out.writeShortLE(stack.nbtData.length);
        if (stack.nbtData.length > 0) {
            out.writeBytes(stack.nbtData);
        }
    }

    public static ItemStack readPeSlot(ByteBuf in) {
        if (in.readableBytes() < 2) {
            return EMPTY;
        }
        int id = in.readShort();
        if (id <= 0) {
            return EMPTY;
        }
        int count = in.readUnsignedByte();
        int damage = in.readShort();
        int nbtLen = in.readUnsignedShortLE();
        byte[] nbt = new byte[0];
        if (nbtLen > 0 && in.readableBytes() >= nbtLen) {
            nbt = new byte[nbtLen];
            in.readBytes(nbt);
        }
        return new ItemStack(id, count, damage, nbt);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ItemStack that)) return false;
        return id == that.id && count == that.count && damage == that.damage && Arrays.equals(nbtData, that.nbtData);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, count, damage, Arrays.hashCode(nbtData));
    }

    @Override
    public String toString() {
        return isEmpty() ? "EMPTY" : (id + ":" + damage + " x" + count);
    }
}
