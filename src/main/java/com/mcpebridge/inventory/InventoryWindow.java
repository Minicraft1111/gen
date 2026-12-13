package com.mcpebridge.inventory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * Authoritative proxy-side inventory, container window, cursor, and variable-grid
 * crafting state machine preventing cursor/slot desync between Java 1.8.8 and PE 0.14.3.
 */
public final class InventoryWindow {

    public enum WindowType {
        PLAYER(0, 2, 1, 5, 45),
        CRAFTING_TABLE(1, 3, 1, 10, 46),
        CHEST_27(0, 0, -1, -1, 63),
        CHEST_54(0, 0, -1, -1, 90),
        FURNACE(2, 0, -1, -1, 39),
        ENCHANTING_TABLE(3, 0, -1, -1, 38),
        BREWING_STAND(4, 0, -1, -1, 40),
        ANVIL(5, 0, -1, -1, 39),
        DISPENSER(6, 0, -1, -1, 45),
        HOPPER(8, 0, -1, -1, 41);

        public final int id;
        public final int craftGridSize;
        public final int craftStartSlot;
        public final int playerStorageStart;
        public final int totalSlots;

        WindowType(int id, int craftGridSize, int craftStartSlot, int playerStorageStart, int totalSlots) {
            this.id = id;
            this.craftGridSize = craftGridSize;
            this.craftStartSlot = craftStartSlot;
            this.playerStorageStart = playerStorageStart;
            this.totalSlots = totalSlots;
        }
    }

    public record ClickOutcome(
            boolean accepted,
            boolean crafted,
            RecipeRegistry.Recipe matchedRecipe,
            List<ItemStack> craftInputs,
            List<Integer> dirtySlots,
            boolean inProgressDrag
    ) {
        public ClickOutcome(
                boolean accepted,
                boolean crafted,
                RecipeRegistry.Recipe matchedRecipe,
                List<ItemStack> craftInputs,
                List<Integer> dirtySlots
        ) {
            this(accepted, crafted, matchedRecipe, craftInputs, dirtySlots, false);
        }
    }

    public record PeSlotSync(int peWindowId, int peSlot, ItemStack javaItem) { }

    private final RecipeRegistry recipeRegistry;
    private final ItemStack[] playerSlots = new ItemStack[45]; // 0=craftOut,1..4=2x2,5..8=armor,9..35=main,36..44=hotbar
    private final ItemStack[] peShadowPlayerSlots = new ItemStack[45];
    private ItemStack cursorItem = ItemStack.EMPTY;
    private int heldHotbarSlot = 0;

    private int activeWindowId = 0;
    private WindowType activeWindowType = WindowType.PLAYER;
    private boolean syntheticActiveWindow = false;
    private ItemStack[] containerSlots = new ItemStack[0];
    private ItemStack[] peShadowContainerSlots = new ItemStack[0];

    private int dragMode = -1;
    private final List<Integer> dragSlots = new ArrayList<>();

    public InventoryWindow(RecipeRegistry recipeRegistry) {
        this.recipeRegistry = recipeRegistry;
        Arrays.fill(playerSlots, ItemStack.EMPTY);
        Arrays.fill(peShadowPlayerSlots, ItemStack.EMPTY);
    }

    public synchronized void openContainer(int windowId, WindowType type) {
        openContainer(windowId, type, false);
    }

    public synchronized void openContainer(int windowId, WindowType type, boolean synthetic) {
        this.activeWindowId = windowId;
        this.activeWindowType = type;
        this.syntheticActiveWindow = synthetic;
        this.containerSlots = new ItemStack[type.totalSlots];
        this.peShadowContainerSlots = new ItemStack[type.totalSlots];
        Arrays.fill(containerSlots, ItemStack.EMPTY);
        Arrays.fill(peShadowContainerSlots, ItemStack.EMPTY);
        int containerPlayerStart = type.totalSlots - 36;
        System.arraycopy(playerSlots, 9, containerSlots, containerPlayerStart, 36);
        System.arraycopy(peShadowPlayerSlots, 9, peShadowContainerSlots, containerPlayerStart, 36);
        this.dragMode = -1;
        this.dragSlots.clear();
    }

    public synchronized void closeActiveContainer() {
        if (activeWindowId != 0) {
            if (activeWindowType.craftGridSize > 0) {
                returnGridItemsToSlots(containerSlots, activeWindowType);
            }
            int containerPlayerStart = activeWindowType.totalSlots - 36;
            System.arraycopy(containerSlots, containerPlayerStart, playerSlots, 9, 36);
            activeWindowId = 0;
            activeWindowType = WindowType.PLAYER;
            syntheticActiveWindow = false;
            containerSlots = new ItemStack[0];
            peShadowContainerSlots = new ItemStack[0];
            dragMode = -1;
            dragSlots.clear();
        }
    }

    public synchronized void returnPlayerCraftAndCursorToStorage() {
        returnGridItemsToSlots(playerSlots, WindowType.PLAYER);
        if (!cursorItem.isEmpty()) {
            ItemStack rem = mergeIntoRange(playerSlots, cursorItem, 9, 45, new ArrayList<>());
            cursorItem = rem;
        }
    }

    private void returnGridItemsToSlots(ItemStack[] slots, WindowType type) {
        if (type.craftGridSize <= 0) {
            return;
        }
        int storageStart = type.totalSlots - 36;
        int gridLen = type.craftGridSize * type.craftGridSize;
        for (int i = 0; i < gridLen; i++) {
            int idx = type.craftStartSlot + i;
            if (!slots[idx].isEmpty()) {
                ItemStack rem = mergeIntoRange(slots, slots[idx], storageStart, type.totalSlots, new ArrayList<>());
                slots[idx] = rem;
            }
        }
        slots[0] = ItemStack.EMPTY;
    }

    public synchronized boolean hasVirtualCraftOrCursorItems() {
        if (!cursorItem.isEmpty()) {
            return true;
        }
        for (int i = 1; i <= 4; i++) {
            if (!playerSlots[i].isEmpty()) {
                return true;
            }
        }
        if (activeWindowId != 0 && activeWindowType.craftGridSize > 0) {
            int gridLen = activeWindowType.craftGridSize * activeWindowType.craftGridSize;
            for (int i = 0; i < gridLen; i++) {
                if (!containerSlots[activeWindowType.craftStartSlot + i].isEmpty()) {
                    return true;
                }
            }
        }
        return false;
    }

    public synchronized int getActiveWindowId() {
        return activeWindowId;
    }

    public synchronized WindowType getActiveWindowType() {
        return activeWindowType;
    }

    public synchronized boolean isSyntheticActiveWindow() {
        return syntheticActiveWindow;
    }

    public synchronized ItemStack getCursorItem() {
        return cursorItem;
    }

    public synchronized void setCursorItem(ItemStack item) {
        this.cursorItem = item == null ? ItemStack.EMPTY : item;
    }

    public synchronized int getHeldHotbarSlot() {
        return heldHotbarSlot;
    }

    public synchronized void setHeldHotbarSlot(int slot) {
        this.heldHotbarSlot = Math.max(0, Math.min(8, slot));
    }

    public synchronized ItemStack getHeldItem() {
        return playerSlots[36 + heldHotbarSlot];
    }

    public synchronized ItemStack[] getWindowSlots(int windowId) {
        return windowId == 0 ? Arrays.copyOf(playerSlots, playerSlots.length)
                : Arrays.copyOf(containerSlots, containerSlots.length);
    }

    public synchronized void setPlayerMainInventoryFromPe(List<ItemStack> peMain36) {
        for (int i = 0; i < Math.min(9, peMain36.size()); i++) {
            ItemStack item = safeItem(peMain36.get(i));
            peShadowPlayerSlots[36 + i] = item;
            if (!hasVirtualCraftOrCursorItems()) {
                playerSlots[36 + i] = item;
            }
        }
        for (int i = 9; i < Math.min(36, peMain36.size()); i++) {
            ItemStack item = safeItem(peMain36.get(i));
            peShadowPlayerSlots[i] = item;
            if (!hasVirtualCraftOrCursorItems()) {
                playerSlots[i] = item;
            }
        }
        if (activeWindowId != 0) {
            int start = activeWindowType.totalSlots - 36;
            System.arraycopy(peShadowPlayerSlots, 9, peShadowContainerSlots, start, 36);
            if (!hasVirtualCraftOrCursorItems()) {
                System.arraycopy(playerSlots, 9, containerSlots, start, 36);
            }
        }
    }

    public synchronized void setArmorFromPe(List<ItemStack> peArmor4) {
        for (int i = 0; i < Math.min(4, peArmor4.size()); i++) {
            ItemStack item = safeItem(peArmor4.get(i));
            peShadowPlayerSlots[5 + i] = item;
            if (!hasVirtualCraftOrCursorItems()) {
                playerSlots[5 + i] = item;
            }
        }
    }

    public synchronized void setPlayerSlotFromJava(int javaSlot, ItemStack item) {
        if (javaSlot >= 0 && javaSlot < playerSlots.length) {
            playerSlots[javaSlot] = safeItem(item);
            if (activeWindowId != 0 && javaSlot >= 9) {
                int start = activeWindowType.totalSlots - 36;
                int offset = javaSlot - 9;
                if (start + offset < containerSlots.length) {
                    containerSlots[start + offset] = playerSlots[javaSlot];
                }
            }
        }
    }

    public synchronized void setSlotFromPe(int windowId, int peSlot, ItemStack item) {
        setPeShadowSlotOnly(windowId, peSlot, item);
        ItemStack safe = safeItem(item);
        if (windowId == 0) {
            int javaSlot = peSlot < 9 ? (36 + peSlot) : peSlot;
            if (javaSlot >= 9 && javaSlot < 45) {
                playerSlots[javaSlot] = safe;
                if (activeWindowId != 0) {
                    int start = activeWindowType.totalSlots - 36;
                    int offset = javaSlot - 9;
                    if (start + offset < containerSlots.length) {
                        containerSlots[start + offset] = safe;
                    }
                }
            }
        } else if (windowId == 0x78 && peSlot >= 0 && peSlot < 4) {
            playerSlots[5 + peSlot] = safe;
        } else if (windowId == activeWindowId && peSlot >= 0 && peSlot < containerSlots.length) {
            containerSlots[peSlot] = safe;
        }
    }

    public synchronized void setPeShadowSlotOnly(int windowId, int peSlot, ItemStack item) {
        ItemStack safe = safeItem(item);
        if (windowId == 0) {
            int javaSlot = peSlot < 9 ? (36 + peSlot) : peSlot;
            if (javaSlot >= 9 && javaSlot < 45) {
                peShadowPlayerSlots[javaSlot] = safe;
                if (activeWindowId != 0) {
                    int start = activeWindowType.totalSlots - 36;
                    int offset = javaSlot - 9;
                    if (start + offset < peShadowContainerSlots.length) {
                        peShadowContainerSlots[start + offset] = safe;
                    }
                }
            }
        } else if (windowId == 0x78 && peSlot >= 0 && peSlot < 4) {
            peShadowPlayerSlots[5 + peSlot] = safe;
        } else if (windowId == activeWindowId && peSlot >= 0 && peSlot < peShadowContainerSlots.length) {
            peShadowContainerSlots[peSlot] = safe;
        }
    }

    /**
     * Computes ordered PE slot updates (removals/reductions FIRST, then additions/increases)
     * so PocketMine Survival BaseTransaction::execute floatingInventory validation never fails.
     * When virtual crafting grid or cursor holds items, PE storage is deferred until committed.
     */
    public synchronized List<PeSlotSync> flushPeDiffOps() {
        if (hasVirtualCraftOrCursorItems()) {
            return List.of();
        }
        List<PeSlotSync> removals = new ArrayList<>();
        List<PeSlotSync> additions = new ArrayList<>();

        // 1. Active non-synthetic container storage slots (chest / furnace)
        if (activeWindowId != 0 && !syntheticActiveWindow && activeWindowType.craftGridSize == 0) {
            int containerOnlyCount = activeWindowType.totalSlots - 36;
            for (int peSlot = 0; peSlot < containerOnlyCount; peSlot++) {
                ItemStack prev = safeItem(peShadowContainerSlots[peSlot]);
                ItemStack next = safeItem(containerSlots[peSlot]);
                if (!prev.equals(next)) {
                    peShadowContainerSlots[peSlot] = next;
                    addOrderedDiff(removals, additions, activeWindowId, peSlot, prev, next);
                }
            }
        }

        // 2. Player armor (Java 5..8 -> PE 0x78 slot 0..3)
        for (int armorIdx = 0; armorIdx < 4; armorIdx++) {
            int javaSlot = 5 + armorIdx;
            ItemStack prev = safeItem(peShadowPlayerSlots[javaSlot]);
            ItemStack next = safeItem(playerSlots[javaSlot]);
            if (!prev.equals(next)) {
                peShadowPlayerSlots[javaSlot] = next;
                addOrderedDiff(removals, additions, 0x78, armorIdx, prev, next);
            }
        }

        // 3. Player main (9..35) + hotbar (36..44 -> PE 0..8)
        for (int javaSlot = 9; javaSlot < 45; javaSlot++) {
            ItemStack prev = safeItem(peShadowPlayerSlots[javaSlot]);
            ItemStack next = safeItem(playerSlots[javaSlot]);
            if (!prev.equals(next)) {
                peShadowPlayerSlots[javaSlot] = next;
                int peSlot = (javaSlot >= 36) ? (javaSlot - 36) : javaSlot;
                addOrderedDiff(removals, additions, 0, peSlot, prev, next);
            }
        }

        List<PeSlotSync> ordered = new ArrayList<>(removals.size() + additions.size());
        ordered.addAll(removals);
        ordered.addAll(additions);
        return ordered;
    }

    private static void addOrderedDiff(
            List<PeSlotSync> removals,
            List<PeSlotSync> additions,
            int peWin,
            int peSlot,
            ItemStack prev,
            ItemStack next
    ) {
        if (next.isEmpty()) {
            removals.add(new PeSlotSync(peWin, peSlot, ItemStack.EMPTY));
        } else if (prev.isEmpty()) {
            additions.add(new PeSlotSync(peWin, peSlot, next));
        } else if (prev.stacksWith(next)) {
            if (next.count() < prev.count()) {
                removals.add(new PeSlotSync(peWin, peSlot, next));
            } else {
                additions.add(new PeSlotSync(peWin, peSlot, next));
            }
        } else {
            // Cross-item swap: empty slot first into PocketMine floatingInventory, then place replacement
            removals.add(new PeSlotSync(peWin, peSlot, ItemStack.EMPTY));
            additions.add(new PeSlotSync(peWin, peSlot, next));
        }
    }

    private static ItemStack safeItem(ItemStack item) {
        return item == null ? ItemStack.EMPTY : item;
    }

    public synchronized ClickOutcome handleJavaClick(
            int windowId,
            int slot,
            int button,
            int mode,
            ItemStack clientClickedItem
    ) {
        if (windowId != 0 && windowId != activeWindowId) {
            return new ClickOutcome(false, false, null, List.of(), List.of());
        }

        ItemStack[] slots = windowId == 0 ? playerSlots : containerSlots;
        WindowType type = windowId == 0 ? WindowType.PLAYER : activeWindowType;
        List<Integer> dirty = new ArrayList<>();

        // Mode 5: Java 1.8.8 Drag-Paint across inventory / crafting grid slots
        if (mode == 5) {
            int stage = button & 0x03;
            int dragType = (button >>> 2) & 0x03;
            if (stage == 0) {
                dragMode = dragType;
                dragSlots.clear();
                return new ClickOutcome(true, false, null, List.of(), dirty, true);
            } else if (stage == 1) {
                if (slot >= 0 && slot < slots.length && !(type.craftGridSize > 0 && slot == 0)) {
                    ItemStack cur = slots[slot];
                    if ((cur.isEmpty() || cur.stacksWith(cursorItem)) && !dragSlots.contains(slot)) {
                        dragSlots.add(slot);
                    }
                }
                return new ClickOutcome(true, false, null, List.of(), dirty, true);
            } else if (stage == 2) {
                boolean touchedCraft = false;
                if (!cursorItem.isEmpty() && !dragSlots.isEmpty()) {
                    int perSlot = (dragMode == 1) ? 1 : (dragMode == 2 ? 64 : Math.max(1, cursorItem.count() / dragSlots.size()));
                    for (int ds : dragSlots) {
                        if (cursorItem.isEmpty()) {
                            break;
                        }
                        if (ds < 0 || ds >= slots.length || (type.craftGridSize > 0 && ds == 0)) {
                            continue;
                        }
                        if (type == WindowType.PLAYER && ds >= 5 && ds <= 8 && !isValidArmorForSlot(ds, cursorItem.id())) {
                            continue;
                        }
                        ItemStack existing = slots[ds];
                        if (existing.isEmpty()) {
                            int place = (dragMode == 2) ? 64 : Math.min(perSlot, cursorItem.count());
                            slots[ds] = cursorItem.withCount(place);
                            if (dragMode != 2) {
                                cursorItem = cursorItem.withCount(cursorItem.count() - place);
                            }
                            dirty.add(ds);
                        } else if (existing.stacksWith(cursorItem) && existing.count() < 64) {
                            int room = 64 - existing.count();
                            int place = (dragMode == 2) ? room : Math.min(room, Math.min(perSlot, cursorItem.count()));
                            slots[ds] = existing.withCount(existing.count() + place);
                            if (dragMode != 2) {
                                cursorItem = cursorItem.withCount(cursorItem.count() - place);
                            }
                            dirty.add(ds);
                        }
                        if (type.craftGridSize > 0 && ds >= type.craftStartSlot
                                && ds < type.craftStartSlot + (type.craftGridSize * type.craftGridSize)) {
                            touchedCraft = true;
                        }
                    }
                }
                dragMode = -1;
                dragSlots.clear();
                if (touchedCraft) {
                    refreshCraftOutput(slots, type, dirty);
                }
                syncTailToPlayer(slots, type);
                return new ClickOutcome(true, false, null, List.of(), dirty, false);
            }
        }

        // Outside-window drop (slot == -999)
        if (slot == -999) {
            if (!cursorItem.isEmpty()) {
                if (button == 0) {
                    cursorItem = ItemStack.EMPTY;
                } else if (button == 1) {
                    cursorItem = cursorItem.withCount(cursorItem.count() - 1);
                }
            }
            return new ClickOutcome(true, false, null, List.of(), dirty);
        }

        if (slot < 0 || slot >= slots.length) {
            return new ClickOutcome(false, false, null, List.of(), dirty);
        }

        // Handle Crafting Result slot (slot 0 in PLAYER 2x2 or CRAFTING_TABLE 3x3)
        if (type.craftGridSize > 0 && slot == 0) {
            return handleCraftResultClick(slots, type, mode == 1, dirty);
        }

        ItemStack current = slots[slot];

        if (mode == 0) { // Standard Left (0) or Right (1) click
            if (type == WindowType.PLAYER && slot >= 5 && slot <= 8
                    && !cursorItem.isEmpty() && !isValidArmorForSlot(slot, cursorItem.id())) {
                return new ClickOutcome(false, false, null, List.of(), dirty);
            }
            if (button == 0) {
                if (cursorItem.isEmpty()) {
                    cursorItem = current;
                    slots[slot] = ItemStack.EMPTY;
                } else if (current.isEmpty()) {
                    slots[slot] = cursorItem;
                    cursorItem = ItemStack.EMPTY;
                } else if (current.stacksWith(cursorItem)) {
                    int space = 64 - current.count();
                    int transfer = Math.min(space, cursorItem.count());
                    slots[slot] = current.withCount(current.count() + transfer);
                    cursorItem = cursorItem.withCount(cursorItem.count() - transfer);
                } else {
                    slots[slot] = cursorItem;
                    cursorItem = current;
                }
            } else if (button == 1) {
                if (cursorItem.isEmpty() && !current.isEmpty()) {
                    int take = (current.count() + 1) / 2;
                    cursorItem = current.withCount(take);
                    slots[slot] = current.withCount(current.count() - take);
                } else if (!cursorItem.isEmpty()) {
                    if (current.isEmpty()) {
                        slots[slot] = cursorItem.withCount(1);
                        cursorItem = cursorItem.withCount(cursorItem.count() - 1);
                    } else if (current.stacksWith(cursorItem) && current.count() < 64) {
                        slots[slot] = current.withCount(current.count() + 1);
                        cursorItem = cursorItem.withCount(cursorItem.count() - 1);
                    } else {
                        slots[slot] = cursorItem;
                        cursorItem = current;
                    }
                }
            }
            dirty.add(slot);
        } else if (mode == 1) { // Shift-Click Quick Move
            if (!current.isEmpty()) {
                int storageStart = type.totalSlots - 36;
                int hotbarStart = type.totalSlots - 9;
                // Java 1.8.8 auto-equips armor when shift-clicking from storage/hotbar into empty armor slots 5..8
                if (type == WindowType.PLAYER && slot >= 9) {
                    int armorSlot = getArmorSlotForJavaItem(current.id());
                    if (armorSlot >= 5 && armorSlot <= 8 && slots[armorSlot].isEmpty()) {
                        slots[armorSlot] = current.withCount(1);
                        slots[slot] = current.withCount(current.count() - 1);
                        dirty.add(armorSlot);
                        dirty.add(slot);
                        syncTailToPlayer(slots, type);
                        return new ClickOutcome(true, false, null, List.of(), dirty);
                    }
                }
                int targetStart;
                int targetEnd;
                if (type.craftGridSize > 0 && slot >= type.craftStartSlot
                        && slot < type.craftStartSlot + (type.craftGridSize * type.craftGridSize)) {
                    targetStart = storageStart;
                    targetEnd = type.totalSlots;
                } else if (slot < storageStart) {
                    targetStart = storageStart;
                    targetEnd = type.totalSlots;
                } else {
                    targetStart = slot >= hotbarStart ? storageStart : hotbarStart;
                    targetEnd = slot >= hotbarStart ? hotbarStart : type.totalSlots;
                }
                ItemStack remaining = mergeIntoRange(slots, current, targetStart, targetEnd, dirty);
                slots[slot] = remaining;
                dirty.add(slot);
            }
        } else if (mode == 2 && button >= 0 && button <= 8) { // Number-key swap with hotbar
            int hotbarSlot = (type.totalSlots - 9) + button;
            ItemStack hotbarItem = slots[hotbarSlot];
            if (type == WindowType.PLAYER && slot >= 5 && slot <= 8
                    && !hotbarItem.isEmpty() && !isValidArmorForSlot(slot, hotbarItem.id())) {
                return new ClickOutcome(false, false, null, List.of(), dirty);
            }
            if (type == WindowType.PLAYER && hotbarSlot >= 5 && hotbarSlot <= 8
                    && !current.isEmpty() && !isValidArmorForSlot(hotbarSlot, current.id())) {
                return new ClickOutcome(false, false, null, List.of(), dirty);
            }
            slots[hotbarSlot] = current;
            slots[slot] = hotbarItem;
            dirty.add(slot);
            dirty.add(hotbarSlot);
        } else if (mode == 3) { // Middle-click Creative clone
            if (cursorItem.isEmpty() && !current.isEmpty()) {
                cursorItem = current.withCount(64);
            }
        } else if (mode == 4 && !current.isEmpty()) { // Drop key
            int dropCount = button == 1 ? current.count() : 1;
            slots[slot] = current.withCount(current.count() - dropCount);
            dirty.add(slot);
        } else if (mode == 6 && !cursorItem.isEmpty() && cursorItem.count() < 64) { // Double-click collect
            int startIdx = (type.craftGridSize > 0) ? type.craftStartSlot : 0;
            for (int pass = 0; pass < 2 && cursorItem.count() < 64; pass++) {
                for (int i = startIdx; i < slots.length && cursorItem.count() < 64; i++) {
                    ItemStack cand = slots[i];
                    if (cand.isEmpty() || !cand.stacksWith(cursorItem)) {
                        continue;
                    }
                    if (pass == 0 && cand.count() >= 64) {
                        continue;
                    }
                    int take = Math.min(64 - cursorItem.count(), cand.count());
                    cursorItem = cursorItem.withCount(cursorItem.count() + take);
                    slots[i] = cand.withCount(cand.count() - take);
                    dirty.add(i);
                }
            }
            if (type.craftGridSize > 0) {
                refreshCraftOutput(slots, type, dirty);
            }
        }

        // Re-evaluate crafting output whenever crafting matrix slots change
        if (type.craftGridSize > 0 && slot >= type.craftStartSlot
                && slot < type.craftStartSlot + (type.craftGridSize * type.craftGridSize)) {
            refreshCraftOutput(slots, type, dirty);
        }

        syncTailToPlayer(slots, type);
        return new ClickOutcome(true, false, null, List.of(), dirty);
    }

    private ClickOutcome handleCraftResultClick(
            ItemStack[] slots,
            WindowType type,
            boolean shiftClick,
            List<Integer> dirty
    ) {
        ItemStack result = slots[0];
        if (result.isEmpty()) {
            return new ClickOutcome(true, false, null, List.of(), dirty);
        }

        int gridLen = type.craftGridSize * type.craftGridSize;
        ItemStack[] grid = Arrays.copyOfRange(slots, type.craftStartSlot, type.craftStartSlot + gridLen);
        Optional<RecipeRegistry.Recipe> matched = recipeRegistry.matchGrid(grid, type.craftGridSize);
        if (matched.isEmpty()) {
            slots[0] = ItemStack.EMPTY;
            dirty.add(0);
            return new ClickOutcome(false, false, null, List.of(), dirty);
        }

        if (!shiftClick) {
            if (!cursorItem.isEmpty() && (!cursorItem.stacksWith(result) || cursorItem.count() + result.count() > 64)) {
                return new ClickOutcome(false, false, null, List.of(), dirty);
            }
            cursorItem = cursorItem.isEmpty() ? result : cursorItem.withCount(cursorItem.count() + result.count());
        } else {
            int storageStart = type.totalSlots - 36;
            ItemStack leftover = mergeIntoRange(slots, result, storageStart, type.totalSlots, dirty);
            if (!leftover.isEmpty()) {
                return new ClickOutcome(false, false, null, List.of(), dirty);
            }
        }

        // Build 3x3 padded 9-slot input array for PocketMine CraftingEventPacket ($y * 3 + $x)
        List<ItemStack> peMatrix9 = new ArrayList<>(9);
        for (int i = 0; i < 9; i++) {
            peMatrix9.add(ItemStack.EMPTY);
        }
        for (int y = 0; y < type.craftGridSize; y++) {
            for (int x = 0; x < type.craftGridSize; x++) {
                int idx = type.craftStartSlot + (y * type.craftGridSize + x);
                if (!slots[idx].isEmpty()) {
                    peMatrix9.set(y * 3 + x, slots[idx].withCount(1));
                    slots[idx] = slots[idx].withCount(slots[idx].count() - 1);
                    dirty.add(idx);
                }
            }
        }

        refreshCraftOutput(slots, type, dirty);
        syncTailToPlayer(slots, type);
        return new ClickOutcome(true, true, matched.get(), peMatrix9, dirty);
    }

    private void refreshCraftOutput(ItemStack[] slots, WindowType type, List<Integer> dirty) {
        int gridLen = type.craftGridSize * type.craftGridSize;
        ItemStack[] grid = Arrays.copyOfRange(slots, type.craftStartSlot, type.craftStartSlot + gridLen);
        Optional<RecipeRegistry.Recipe> matched = recipeRegistry.matchGrid(grid, type.craftGridSize);
        slots[0] = matched.map(RecipeRegistry.Recipe::result).orElse(ItemStack.EMPTY);
        dirty.add(0);
    }

    private static ItemStack mergeIntoRange(
            ItemStack[] slots,
            ItemStack item,
            int start,
            int end,
            List<Integer> dirty
    ) {
        ItemStack rem = item;
        for (int i = start; i < end && !rem.isEmpty(); i++) {
            if (slots[i].stacksWith(rem) && slots[i].count() < 64) {
                int add = Math.min(64 - slots[i].count(), rem.count());
                slots[i] = slots[i].withCount(slots[i].count() + add);
                rem = rem.withCount(rem.count() - add);
                dirty.add(i);
            }
        }
        for (int i = start; i < end && !rem.isEmpty(); i++) {
            if (slots[i].isEmpty()) {
                slots[i] = rem;
                rem = ItemStack.EMPTY;
                dirty.add(i);
            }
        }
        return rem;
    }

    private void syncTailToPlayer(ItemStack[] slots, WindowType type) {
        if (type != WindowType.PLAYER) {
            int start = type.totalSlots - 36;
            System.arraycopy(slots, start, playerSlots, 9, 36);
        }
    }

    public static int getArmorSlotForJavaItem(int javaItemId) {
        return switch (javaItemId) {
            case 298, 302, 306, 310, 314, 86, 397 -> 5; // Helmet / Pumpkin / Skull
            case 299, 303, 307, 311, 315 -> 6;          // Chestplate
            case 300, 304, 308, 312, 316 -> 7;          // Leggings
            case 301, 305, 309, 313, 317 -> 8;          // Boots
            default -> -1;
        };
    }

    public static boolean isValidArmorForSlot(int javaSlot, int javaItemId) {
        if (javaSlot < 5 || javaSlot > 8) {
            return true;
        }
        return getArmorSlotForJavaItem(javaItemId) == javaSlot;
    }
}
