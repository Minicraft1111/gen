package com.mcpebridge.inventory;

import com.mcpebridge.registry.BlockPaletteTranslator;
import io.netty.buffer.ByteBuf;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Variable-grid (2x2 & 3x3) Recipe Registry supporting both Shaped (with tight bounding-box
 * auto-trimming + horizontal mirroring) and Shapeless recipes, synchronized dynamically
 * from MCPE 0.14.3 CraftingDataPacket (0xBA).
 */
public final class RecipeRegistry {

    public sealed interface Recipe permits ShapedRecipe, ShapelessRecipe {
        UUID id();
        ItemStack result();
        ItemStack peResult();
        boolean isBig();
    }

    public record ShapedRecipe(
            UUID id,
            int width,
            int height,
            ItemStack[] ingredients,
            ItemStack result,
            ItemStack peResult,
            boolean isBig
    ) implements Recipe {
        public ShapedRecipe(UUID id, int width, int height, ItemStack[] ingredients, ItemStack result) {
            this(id, width, height, ingredients, result, result, width > 2 || height > 2);
        }
    }

    public record ShapelessRecipe(
            UUID id,
            List<ItemStack> ingredients,
            ItemStack result,
            ItemStack peResult,
            boolean isBig
    ) implements Recipe {
        public ShapelessRecipe(UUID id, List<ItemStack> ingredients, ItemStack result) {
            this(id, ingredients, result, result, ingredients.size() > 4);
        }
    }

    private final List<Recipe> recipes = new ArrayList<>();

    public static RecipeRegistry createDefault() {
        RecipeRegistry reg = new RecipeRegistry();
        reg.seedCoreRecipes();
        return reg;
    }

    public synchronized void clearDynamicAndLoad(ByteBuf craftingDataPacketBody) {
        clearDynamicAndLoad(craftingDataPacketBody, BlockPaletteTranslator.createDefault());
    }

    public synchronized void clearDynamicAndLoad(ByteBuf craftingDataPacketBody, BlockPaletteTranslator translator) {
        if (craftingDataPacketBody.readableBytes() < 4) {
            return;
        }
        int entryCount = craftingDataPacketBody.readInt();
        List<Recipe> parsed = new ArrayList<>();
        for (int i = 0; i < entryCount && craftingDataPacketBody.readableBytes() >= 8; i++) {
            int entryType = craftingDataPacketBody.readInt();
            int entryLen = craftingDataPacketBody.readInt();
            if (entryLen <= 0 || craftingDataPacketBody.readableBytes() < entryLen) {
                if (entryLen > 0) {
                    craftingDataPacketBody.skipBytes(Math.min(entryLen, craftingDataPacketBody.readableBytes()));
                }
                continue;
            }
            ByteBuf slice = craftingDataPacketBody.readSlice(entryLen);
            if (entryType == 0) { // ENTRY_SHAPELESS
                int ingCount = slice.readInt();
                List<ItemStack> javaIngs = new ArrayList<>(ingCount);
                for (int k = 0; k < ingCount; k++) {
                    ItemStack peIng = ItemStack.readPeSlot(slice);
                    javaIngs.add(normalizeIngredientForJava(peIng, translator));
                }
                int outCount = slice.readInt();
                ItemStack peResult = outCount > 0 ? ItemStack.readPeSlot(slice) : ItemStack.EMPTY;
                UUID uuid = slice.readableBytes() >= 16
                        ? new UUID(slice.readLong(), slice.readLong())
                        : UUID.randomUUID();
                if (!peResult.isEmpty()) {
                    ItemStack javaResult = peResult.toJavaCompatible(translator);
                    parsed.add(new ShapelessRecipe(uuid, javaIngs, javaResult, peResult, javaIngs.size() > 4));
                }
            } else if (entryType == 1) { // ENTRY_SHAPED
                int width = slice.readInt();
                int height = slice.readInt();
                if (width <= 0 || height <= 0 || width > 3 || height > 3) {
                    continue;
                }
                // PocketMine 0.14.3 CraftingDataPacket::writeShapedRecipe writes:
                // for ($z = 0; $z < $width; ++$z) for ($x = 0; $x < $height; ++$x) putSlot(getIngredient($x, $z))
                // Notice: for square recipes (width == height) all cells are intact at [z * width + x].
                // For non-square recipes (width != height, e.g. 3x1 bread/slabs, 2x3 doors), PocketMine swaps x/z
                // bounds and omits cells, so we advance past the slots, read peResult + server UUID, and bind that
                // server UUID onto the matching core recipe rather than replacing its shape with truncated slots.
                ItemStack[] rawGrid = new ItemStack[width * height];
                for (int z = 0; z < width; z++) {
                    for (int x = 0; x < height; x++) {
                        ItemStack peIng = ItemStack.readPeSlot(slice);
                        if (width == height) {
                            rawGrid[z * width + x] = normalizeIngredientForJava(peIng, translator);
                        }
                    }
                }

                int outCount = slice.readInt();
                ItemStack peResult = outCount > 0 ? ItemStack.readPeSlot(slice) : ItemStack.EMPTY;
                UUID uuid = slice.readableBytes() >= 16
                        ? new UUID(slice.readLong(), slice.readLong())
                        : UUID.randomUUID();
                if (!peResult.isEmpty()) {
                    ItemStack javaResult = peResult.toJavaCompatible(translator);
                    if (width == height) {
                        for (int idx = 0; idx < rawGrid.length; idx++) {
                            if (rawGrid[idx] == null) {
                                rawGrid[idx] = ItemStack.EMPTY;
                            }
                        }
                        ShapedRecipe trimmed = trimShapedRecipe(uuid, width, height, rawGrid, javaResult, peResult);
                        if (trimmed != null) {
                            parsed.add(trimmed);
                        }
                    } else {
                        bindServerUuidToCoreRecipe(parsed, uuid, width > 2 || height > 2, javaResult, peResult);
                    }
                }
            }
        }
        if (!parsed.isEmpty()) {
            // Keep any remaining core recipes not replaced in parsed, with dynamic server recipes prioritized first
            List<Recipe> combined = new ArrayList<>(parsed.size() + recipes.size());
            combined.addAll(parsed);
            for (Recipe core : recipes) {
                combined.add(core);
            }
            recipes.clear();
            recipes.addAll(combined);
        }
    }

    private void bindServerUuidToCoreRecipe(
            List<Recipe> parsed,
            UUID serverUuid,
            boolean isBig,
            ItemStack javaResult,
            ItemStack peResult
    ) {
        for (Recipe core : recipes) {
            if (core instanceof ShapedRecipe shaped
                    && shaped.result().id() == javaResult.id()
                    && shaped.result().count() == javaResult.count()
                    && (shaped.result().damage() == javaResult.damage() || shaped.result().damage() == 0)) {
                parsed.add(new ShapedRecipe(
                        serverUuid,
                        shaped.width(),
                        shaped.height(),
                        shaped.ingredients(),
                        javaResult,
                        peResult,
                        isBig || shaped.isBig()
                ));
                return;
            }
        }
    }

    private static ItemStack normalizeIngredientForJava(ItemStack peIng, BlockPaletteTranslator translator) {
        if (peIng == null || peIng.isEmpty()) {
            return ItemStack.EMPTY;
        }
        if (peIng.damage() == -1 || peIng.damage() == 32767) {
            BlockPaletteTranslator.MappedState mapped = translator.peItemToJava(peIng.id(), 0);
            return new ItemStack(mapped.id(), peIng.count(), -1, new byte[0]);
        }
        return peIng.toJavaCompatible(translator);
    }

    /**
     * Trims empty outer rows & columns (like PocketMine's "X ", "X " sticks or "PSP","PSP","   " fences)
     * so tight bounding boxes in matchGrid always match properly.
     */
    public static ShapedRecipe trimShapedRecipe(
            UUID id,
            int rawW,
            int rawH,
            ItemStack[] rawGrid,
            ItemStack javaResult,
            ItemStack peResult
    ) {
        int minX = rawW, maxX = -1, minY = rawH, maxY = -1;
        for (int y = 0; y < rawH; y++) {
            for (int x = 0; x < rawW; x++) {
                ItemStack s = rawGrid[y * rawW + x];
                if (s != null && !s.isEmpty()) {
                    minX = Math.min(minX, x);
                    maxX = Math.max(maxX, x);
                    minY = Math.min(minY, y);
                    maxY = Math.max(maxY, y);
                }
            }
        }
        if (maxX < minX || maxY < minY) {
            return null;
        }
        int trimW = maxX - minX + 1;
        int trimH = maxY - minY + 1;
        ItemStack[] trimmed = new ItemStack[trimW * trimH];
        for (int y = 0; y < trimH; y++) {
            for (int x = 0; x < trimW; x++) {
                ItemStack s = rawGrid[(minY + y) * rawW + (minX + x)];
                trimmed[y * trimW + x] = s == null ? ItemStack.EMPTY : s;
            }
        }
        boolean isBig = rawW > 2 || rawH > 2;
        return new ShapedRecipe(id, trimW, trimH, trimmed, javaResult, peResult, isBig);
    }

    public synchronized Optional<Recipe> matchGrid(ItemStack[] grid, int gridSize) {
        int minX = gridSize, maxX = -1, minY = gridSize, maxY = -1;
        List<ItemStack> nonEmpty = new ArrayList<>();
        for (int y = 0; y < gridSize; y++) {
            for (int x = 0; x < gridSize; x++) {
                ItemStack stack = grid[y * gridSize + x];
                if (stack != null && !stack.isEmpty()) {
                    nonEmpty.add(stack);
                    minX = Math.min(minX, x);
                    maxX = Math.max(maxX, x);
                    minY = Math.min(minY, y);
                    maxY = Math.max(maxY, y);
                }
            }
        }
        if (nonEmpty.isEmpty()) {
            return Optional.empty();
        }

        int boxW = maxX - minX + 1;
        int boxH = maxY - minY + 1;

        for (Recipe recipe : recipes) {
            if (recipe instanceof ShapedRecipe shaped) {
                if (shaped.width() == boxW && shaped.height() == boxH) {
                    if (matchesBox(grid, gridSize, minX, minY, shaped, false)
                            || matchesBox(grid, gridSize, minX, minY, shaped, true)) {
                        return Optional.of(shaped);
                    }
                }
            } else if (recipe instanceof ShapelessRecipe shapeless) {
                if (matchesShapeless(nonEmpty, shapeless.ingredients())) {
                    return Optional.of(shapeless);
                }
            }
        }
        return Optional.empty();
    }

    private static boolean matchesBox(
            ItemStack[] grid,
            int gridSize,
            int startX,
            int startY,
            ShapedRecipe recipe,
            boolean mirror
    ) {
        for (int ry = 0; ry < recipe.height(); ry++) {
            for (int rx = 0; rx < recipe.width(); rx++) {
                int gx = startX + (mirror ? (recipe.width() - 1 - rx) : rx);
                int gy = startY + ry;
                ItemStack actual = grid[gy * gridSize + gx];
                ItemStack expected = recipe.ingredients()[ry * recipe.width() + rx];
                if (!actual.matchesIngredient(expected)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean matchesShapeless(List<ItemStack> inputs, List<ItemStack> required) {
        if (inputs.size() != required.size()) {
            return false;
        }
        boolean[] used = new boolean[inputs.size()];
        for (ItemStack req : required) {
            boolean found = false;
            for (int i = 0; i < inputs.size(); i++) {
                if (!used[i] && inputs.get(i).matchesIngredient(req)) {
                    used[i] = true;
                    found = true;
                    break;
                }
            }
            if (!found) {
                return false;
            }
        }
        return true;
    }

    private void seedCoreRecipes() {
        recipes.add(new ShapelessRecipe(
                UUID.nameUUIDFromBytes("planks_oak".getBytes()),
                List.of(ItemStack.of(17, 1, 0)),
                ItemStack.of(5, 4, 0)
        ));
        recipes.add(new ShapedRecipe(
                UUID.nameUUIDFromBytes("sticks".getBytes()),
                1, 2,
                new ItemStack[]{ItemStack.of(5, 1, -1), ItemStack.of(5, 1, -1)},
                ItemStack.of(280, 4, 0)
        ));
        recipes.add(new ShapedRecipe(
                UUID.nameUUIDFromBytes("crafting_table".getBytes()),
                2, 2,
                new ItemStack[]{
                        ItemStack.of(5, 1, -1), ItemStack.of(5, 1, -1),
                        ItemStack.of(5, 1, -1), ItemStack.of(5, 1, -1)
                },
                ItemStack.of(58, 1, 0)
        ));
        recipes.add(new ShapedRecipe(
                UUID.nameUUIDFromBytes("torch".getBytes()),
                1, 2,
                new ItemStack[]{ItemStack.of(263, 1, -1), ItemStack.of(280, 1, 0)},
                ItemStack.of(50, 4, 0)
        ));
        recipes.add(new ShapedRecipe(
                UUID.nameUUIDFromBytes("furnace".getBytes()),
                3, 3,
                new ItemStack[]{
                        ItemStack.of(4, 1, 0), ItemStack.of(4, 1, 0), ItemStack.of(4, 1, 0),
                        ItemStack.of(4, 1, 0), ItemStack.EMPTY, ItemStack.of(4, 1, 0),
                        ItemStack.of(4, 1, 0), ItemStack.of(4, 1, 0), ItemStack.of(4, 1, 0)
                },
                ItemStack.of(61, 1, 0)
        ));
        recipes.add(new ShapedRecipe(
                UUID.nameUUIDFromBytes("chest".getBytes()),
                3, 3,
                new ItemStack[]{
                        ItemStack.of(5, 1, -1), ItemStack.of(5, 1, -1), ItemStack.of(5, 1, -1),
                        ItemStack.of(5, 1, -1), ItemStack.EMPTY, ItemStack.of(5, 1, -1),
                        ItemStack.of(5, 1, -1), ItemStack.of(5, 1, -1), ItemStack.of(5, 1, -1)
                },
                ItemStack.of(54, 1, 0)
        ));
        recipes.add(new ShapedRecipe(
                UUID.nameUUIDFromBytes("wooden_pickaxe".getBytes()),
                3, 3,
                new ItemStack[]{
                        ItemStack.of(5, 1, -1), ItemStack.of(5, 1, -1), ItemStack.of(5, 1, -1),
                        ItemStack.EMPTY, ItemStack.of(280, 1, 0), ItemStack.EMPTY,
                        ItemStack.EMPTY, ItemStack.of(280, 1, 0), ItemStack.EMPTY
                },
                ItemStack.of(270, 1, 0)
        ));
        recipes.add(new ShapedRecipe(
                UUID.nameUUIDFromBytes("stone_pickaxe".getBytes()),
                3, 3,
                new ItemStack[]{
                        ItemStack.of(4, 1, 0), ItemStack.of(4, 1, 0), ItemStack.of(4, 1, 0),
                        ItemStack.EMPTY, ItemStack.of(280, 1, 0), ItemStack.EMPTY,
                        ItemStack.EMPTY, ItemStack.of(280, 1, 0), ItemStack.EMPTY
                },
                ItemStack.of(274, 1, 0)
        ));
        recipes.add(new ShapedRecipe(
                UUID.nameUUIDFromBytes("iron_pickaxe".getBytes()),
                3, 3,
                new ItemStack[]{
                        ItemStack.of(265, 1, 0), ItemStack.of(265, 1, 0), ItemStack.of(265, 1, 0),
                        ItemStack.EMPTY, ItemStack.of(280, 1, 0), ItemStack.EMPTY,
                        ItemStack.EMPTY, ItemStack.of(280, 1, 0), ItemStack.EMPTY
                },
                ItemStack.of(257, 1, 0)
        ));
        recipes.add(new ShapedRecipe(
                UUID.nameUUIDFromBytes("bread".getBytes()),
                3, 1,
                new ItemStack[]{ItemStack.of(296, 1, 0), ItemStack.of(296, 1, 0), ItemStack.of(296, 1, 0)},
                ItemStack.of(297, 1, 0)
        ));
        // Wooden & Stone & Iron Swords (1x3 -> bindable to server UUID)
        recipes.add(new ShapedRecipe(
                UUID.nameUUIDFromBytes("wooden_sword".getBytes()),
                1, 3,
                new ItemStack[]{ItemStack.of(5, 1, -1), ItemStack.of(5, 1, -1), ItemStack.of(280, 1, 0)},
                ItemStack.of(268, 1, 0)
        ));
        recipes.add(new ShapedRecipe(
                UUID.nameUUIDFromBytes("stone_sword".getBytes()),
                1, 3,
                new ItemStack[]{ItemStack.of(4, 1, 0), ItemStack.of(4, 1, 0), ItemStack.of(280, 1, 0)},
                ItemStack.of(272, 1, 0)
        ));
        recipes.add(new ShapedRecipe(
                UUID.nameUUIDFromBytes("iron_sword".getBytes()),
                1, 3,
                new ItemStack[]{ItemStack.of(265, 1, 0), ItemStack.of(265, 1, 0), ItemStack.of(280, 1, 0)},
                ItemStack.of(267, 1, 0)
        ));
        // Oak Door (2x3)
        recipes.add(new ShapedRecipe(
                UUID.nameUUIDFromBytes("oak_door".getBytes()),
                2, 3,
                new ItemStack[]{
                        ItemStack.of(5, 1, -1), ItemStack.of(5, 1, -1),
                        ItemStack.of(5, 1, -1), ItemStack.of(5, 1, -1),
                        ItemStack.of(5, 1, -1), ItemStack.of(5, 1, -1)
                },
                ItemStack.of(324, 3, 0)
        ));
        // Wooden Slab (3x1) & Stone Slab (3x1)
        recipes.add(new ShapedRecipe(
                UUID.nameUUIDFromBytes("wood_slab".getBytes()),
                3, 1,
                new ItemStack[]{ItemStack.of(5, 1, -1), ItemStack.of(5, 1, -1), ItemStack.of(5, 1, -1)},
                ItemStack.of(126, 6, 0)
        ));
        recipes.add(new ShapedRecipe(
                UUID.nameUUIDFromBytes("stone_slab".getBytes()),
                3, 1,
                new ItemStack[]{ItemStack.of(1, 1, 0), ItemStack.of(1, 1, 0), ItemStack.of(1, 1, 0)},
                ItemStack.of(44, 6, 0)
        ));
        // Bed (3x2)
        recipes.add(new ShapedRecipe(
                UUID.nameUUIDFromBytes("bed".getBytes()),
                3, 2,
                new ItemStack[]{
                        ItemStack.of(35, 1, -1), ItemStack.of(35, 1, -1), ItemStack.of(35, 1, -1),
                        ItemStack.of(5, 1, -1), ItemStack.of(5, 1, -1), ItemStack.of(5, 1, -1)
                },
                ItemStack.of(355, 1, 0)
        ));
        // Bowl (3x2) & Bucket (3x2) & Boat (3x2) & Paper (3x1)
        recipes.add(new ShapedRecipe(
                UUID.nameUUIDFromBytes("bowl".getBytes()),
                3, 2,
                new ItemStack[]{
                        ItemStack.of(5, 1, -1), ItemStack.EMPTY, ItemStack.of(5, 1, -1),
                        ItemStack.EMPTY, ItemStack.of(5, 1, -1), ItemStack.EMPTY
                },
                ItemStack.of(281, 4, 0)
        ));
        recipes.add(new ShapedRecipe(
                UUID.nameUUIDFromBytes("bucket".getBytes()),
                3, 2,
                new ItemStack[]{
                        ItemStack.of(265, 1, 0), ItemStack.EMPTY, ItemStack.of(265, 1, 0),
                        ItemStack.EMPTY, ItemStack.of(265, 1, 0), ItemStack.EMPTY
                },
                ItemStack.of(325, 1, 0)
        ));
        recipes.add(new ShapedRecipe(
                UUID.nameUUIDFromBytes("paper".getBytes()),
                3, 1,
                new ItemStack[]{ItemStack.of(338, 1, 0), ItemStack.of(338, 1, 0), ItemStack.of(338, 1, 0)},
                ItemStack.of(339, 3, 0)
        ));
    }

    public synchronized List<Recipe> getRecipes() {
        return Arrays.asList(recipes.toArray(new Recipe[0]));
    }
}
