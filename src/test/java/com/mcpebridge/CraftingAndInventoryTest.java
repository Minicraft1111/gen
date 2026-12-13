package com.mcpebridge;

import com.mcpebridge.inventory.InventoryWindow;
import com.mcpebridge.inventory.ItemStack;
import com.mcpebridge.inventory.RecipeRegistry;
import com.mcpebridge.registry.BlockPaletteTranslator;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CraftingAndInventoryTest {

    @Test
    void variableGridCraftAndCursorSyncWorksWithoutDesync() {
        RecipeRegistry registry = RecipeRegistry.createDefault();
        InventoryWindow window = new InventoryWindow(registry);
        BlockPaletteTranslator blocks = BlockPaletteTranslator.createDefault();

        // Populate player hotbar slot 0 (Java 36) with 4 Oak Planks (5:0)
        window.setSlotFromPe(0, 0, ItemStack.of(5, 4, 0));

        // Open 2x2 crafting inside player window (slots 1..4)
        // Left-click hotbar slot 36 -> moves 4 planks to cursor
        window.handleJavaClick(0, 36, 0, 0, ItemStack.EMPTY);
        assertEquals(4, window.getCursorItem().count());

        // Right-click slots 1, 2, 3, 4 -> places 1 plank in each 2x2 slot
        window.handleJavaClick(0, 1, 1, 0, ItemStack.EMPTY);
        window.handleJavaClick(0, 2, 1, 0, ItemStack.EMPTY);
        window.handleJavaClick(0, 3, 1, 0, ItemStack.EMPTY);
        window.handleJavaClick(0, 4, 1, 0, ItemStack.EMPTY);
        assertTrue(window.getCursorItem().isEmpty());

        // Output slot 0 should now contain 1 Crafting Table (58)
        assertEquals(58, window.getWindowSlots(0)[0].id());

        // Claim crafted result
        InventoryWindow.ClickOutcome outcome = window.handleJavaClick(0, 0, 0, 0, ItemStack.EMPTY);
        assertTrue(outcome.accepted());
        assertTrue(outcome.crafted());
        assertEquals(58, window.getCursorItem().id());
        assertEquals(9, outcome.craftInputs().size());
        assertEquals(4, outcome.craftInputs().stream().filter(s -> !s.isEmpty()).count());

        // Test NBT/fallback stripping for Java 1.8.8 -> PE 0.14.3
        ItemStack prismarine = new ItemStack(168, 2, 0, new byte[]{10, 0, 0});
        ItemStack peSafe = prismarine.toPeCompatible(blocks);
        assertEquals(98, peSafe.id()); // Graceful fallback to Stone Bricks
        assertEquals(0, peSafe.nbtData().length);
    }
}
