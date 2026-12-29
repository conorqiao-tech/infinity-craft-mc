package dev.convergence;

import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.arguments.IntegerArgument;
import net.minecraft.commands.arguments.StringArgument;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.suggestions.SuggestionContext;
import net.minecraft.commands.suggestions.SuggestionProviders;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.NonNullList;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.item.crafting.CraftingInput;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.item.crafting.ShapedRecipe;
import net.minecraft.world.item.crafting.ShapelessRecipe;
import net.minecraft.world.item.crafting.SingleRecipeInput;
import net.minecraft.world.item.crafting.StonecutterRecipe;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.BlockHitResult;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Server-side Vanilla+ Stonecutter & Single-Ingredient Workshop utility (/cutter).
 *
 * <p>All recipe yields are resolved dynamically from the server's {@link RecipeManager}
 * with explicit separation between {@link RecipeSource#STONECUTTER} and
 * {@link RecipeSource#CRAFTING_TABLE}. Never consumes custom, renamed, enchanted,
 * damaged, non-vanilla, or oversized items. Executes atomic 1-tick swaps across main
 * inventory slots 0..35 only after full virtual pre-validation.</p>
 */
final class StonecutterCraft {
    static final String STATE_KEY = "stonecutter_craft_v1";
    static final int FORMAT_VERSION = 1;
    static final int MENU_SIZE = 27;
    static final int MAX_CRAFT_COUNT = 64;
    static final int QUICK_MOVE_BATCH = 8;
    static final int MAX_OVERLAY_CODE_POINTS = 120;

    private static final int MAIN_INVENTORY_SIZE = 36;
    private static final int RECIPE_SLOTS_PER_PAGE = 18;
    private static final int LIST_PAGE_SIZE = 8;
    private static final int MAX_CHAT_CODE_POINTS = 240;
    private static final long REFUSAL_COOLDOWN_TICKS = 20L;
    private static final double BLOCK_REACH_SQR = 6.5 * 6.5;

    private static final String FIELD_FORMAT = "format";
    private static final String FIELD_MODES = "modes";
    private static final String FIELD_SHORTCUT = "shortcut";
    private static final String FIELD_FEEDBACK = "feedback";
    private static final String FIELD_CRAFTS = "crafts";

    private static final String TAB_HAND = "hand";
    private static final String TAB_STONECUTTER = "stonecutter";
    private static final String TAB_CRAFTING = "crafting";

    private static final int SLOT_TAB_HAND = 18;
    private static final int SLOT_TAB_STONECUTTER = 19;
    private static final int SLOT_TAB_CRAFTING = 20;
    private static final int SLOT_PREV = 21;
    private static final int SLOT_STATUS = 22;
    private static final int SLOT_NEXT = 23;
    private static final int SLOT_SHORTCUT = 24;
    private static final int SLOT_FEEDBACK = 25;
    private static final int SLOT_CLOSE = 26;

    private static final Object CACHE_LOCK = new Object();
    private static volatile RecipeManager cachedManager;
    private static volatile List<RecipeEntry> cachedRecipes = List.of();
    private static volatile Map<String, RecipeEntry> cachedById = Map.of();
    private static volatile Map<String, LiveRecipeMeta> cachedMetaById = Map.of();

    private static final Map<UUID, Long> LAST_REFUSAL_TICK = new ConcurrentHashMap<>();

    private static final Set<String> ALLOWED_TOP_KEYS = Set.of(FIELD_FORMAT, FIELD_MODES);
    private static final Set<String> ALLOWED_MODE_KEYS = Set.of("survival", "hardcore", "creative");
    private static final Set<String> ALLOWED_ENTRY_KEYS = Set.of(FIELD_SHORTCUT, FIELD_FEEDBACK, FIELD_CRAFTS);

    enum RecipeSource {
        STONECUTTER("Stonecutter", "sc"),
        CRAFTING_TABLE("Crafting Table", "ct");

        private final String label;
        private final String prefix;

        RecipeSource(String label, String prefix) {
            this.label = label;
            this.prefix = prefix;
        }

        String label() {
            return label;
        }

        String prefix() {
            return prefix;
        }
    }

    record RecipeEntry(String id, RecipeSource source, Item input, int inputCount, Item output, int outputCount) {}

    enum Outcome {
        CRAFTED,
        REFUSED,
        SPECTATOR,
        LOCKED_NBT,
        UNKNOWN_RECIPE,
        MISSING_INPUT,
        OVERSIZED_STACK,
        UNSAFE_ITEM,
        NO_ROOM
    }

    private record ModeState(boolean shortcut, boolean feedback, long crafts, boolean locked) {}

    private record Candidate(RecipeSource source, Item input, int inputCount, Item output, int outputCount) {}

    private record LiveRecipeMeta(
        ResourceKey<Recipe<?>> recipeKey,
        boolean stonecutter,
        int width,
        int height,
        boolean[] occupiedMask
    ) {}

    private record SimResult(boolean ok, List<ItemStack> nextSlots) {}

    private StonecutterCraft() {}

    static void register() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> registerCommands(dispatcher));
        UseBlockCallback.EVENT.register(StonecutterCraft::onUseBlock);
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            ServerPlayer active = server.getPlayerList().getPlayer(handler.player.getUUID());
            if (active != null && active != handler.player) return;
            long now = server.overworld() != null ? server.overworld().getGameTime() : 0L;
            LAST_REFUSAL_TICK.entrySet().removeIf(e -> {
                long last = e.getValue();
                return now < last || now - last >= REFUSAL_COOLDOWN_TICKS;
            });
        });
        ServerLifecycleEvents.END_DATA_PACK_RELOAD.register((server, resourceManager, success) -> clearRecipeCache());
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> clearRuntimeStateForTest());
    }

    static void clearRuntimeStateForTest() {
        LAST_REFUSAL_TICK.clear();
        clearRecipeCache();
    }

    static void replaceDisplayedRecipeForTest(AbstractContainerMenu menu, int slot, RecipeEntry entry) {
        if (menu instanceof CutterMenu cm && slot >= 0 && slot < cm.displayed.size()) {
            cm.displayed.set(slot, entry);
        }
    }

    private static void clearRecipeCache() {
        synchronized (CACHE_LOCK) {
            cachedManager = null;
            cachedRecipes = List.of();
            cachedById = Map.of();
            cachedMetaById = Map.of();
        }
    }

    // -------------------------------------------------------------------------
    // Text sanitization (plain text + ·, strips §., stray §, control/format, PUA)
    // -------------------------------------------------------------------------

    static String sanitize(String input) {
        if (input == null || input.isEmpty()) return "";
        StringBuilder out = new StringBuilder(input.length());
        int i = 0;
        int len = input.length();
        boolean prevSpace = false;
        while (i < len) {
            int cp = input.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == '§') {
                if (i < len) {
                    int nextCp = input.codePointAt(i);
                    i += Character.charCount(nextCp);
                }
                continue;
            }
            if (Character.isISOControl(cp)
                || Character.getType(cp) == Character.FORMAT
                || (cp >= 0xE000 && cp <= 0xF8FF)) {
                continue;
            }
            if (Character.isWhitespace(cp)) {
                if (!prevSpace && out.length() > 0) {
                    out.append(' ');
                    prevSpace = true;
                }
                continue;
            }
            out.appendCodePoint(cp);
            prevSpace = false;
        }
        int end = out.length();
        while (end > 0 && out.charAt(end - 1) == ' ') {
            end--;
        }
        return end == out.length() ? out.toString() : out.substring(0, end);
    }

    static String capOverlay(String input) {
        return capCodePoints(sanitize(input), MAX_OVERLAY_CODE_POINTS);
    }

    private static String capChat(String input) {
        return capCodePoints(sanitize(input), MAX_CHAT_CODE_POINTS);
    }

    private static String capCodePoints(String clean, int maxCodePoints) {
        if (clean == null || clean.isEmpty() || maxCodePoints <= 0) return "";
        if (clean.codePointCount(0, clean.length()) <= maxCodePoints) return clean;
        int endIndex = clean.offsetByCodePoints(0, maxCodePoints);
        return clean.substring(0, endIndex);
    }

    // -------------------------------------------------------------------------
    // Dynamic recipe discovery from server RecipeManager (zero hardcoded yields)
    // -------------------------------------------------------------------------

    static List<RecipeEntry> recipes(ServerLevel level) {
        if (level == null || level.getServer() == null) return List.of();
        RecipeManager manager = level.getServer().getRecipeManager();
        if (cachedManager == manager) return cachedRecipes;
        synchronized (CACHE_LOCK) {
            if (cachedManager == manager) return cachedRecipes;
            Map<String, LiveRecipeMeta> metaById = new LinkedHashMap<>();
            List<RecipeEntry> built = buildRecipeCache(level, manager, metaById);
            Map<String, RecipeEntry> byId = new LinkedHashMap<>(built.size());
            for (RecipeEntry entry : built) {
                byId.put(entry.id(), entry);
            }
            cachedRecipes = Collections.unmodifiableList(built);
            cachedById = Collections.unmodifiableMap(byId);
            cachedMetaById = Collections.unmodifiableMap(metaById);
            cachedManager = manager;
            return cachedRecipes;
        }
    }

    static RecipeEntry findRecipe(ServerLevel level, String id) {
        if (level == null || id == null || id.isEmpty()) return null;
        recipes(level);
        return cachedById.get(id.toLowerCase(Locale.ROOT));
    }

    private static LiveRecipeMeta findMeta(ServerLevel level, String id) {
        if (level == null || id == null || id.isEmpty()) return null;
        recipes(level);
        return cachedMetaById.get(id.toLowerCase(Locale.ROOT));
    }

    private static boolean isVanillaRecipeKey(ResourceKey<Recipe<?>> key) {
        return key != null && key.identifier() != null && "minecraft".equals(key.identifier().getNamespace());
    }

    private static List<RecipeEntry> buildRecipeCache(
        ServerLevel level,
        RecipeManager manager,
        Map<String, LiveRecipeMeta> metaOut
    ) {
        Map<Candidate, LiveRecipeMeta> dedup = new LinkedHashMap<>();
        for (RecipeHolder<?> holder : manager.getRecipes()) {
            if (!isVanillaRecipeKey(holder.id())) continue;
            Recipe<?> recipe = holder.value();
            if (recipe instanceof StonecutterRecipe sc) {
                collectStonecutterRecipe(level, holder.id(), sc, dedup);
            } else if (recipe instanceof ShapedRecipe shaped) {
                collectShapedRecipe(level, holder.id(), shaped, dedup);
            } else if (recipe instanceof ShapelessRecipe shapeless) {
                collectShapelessRecipe(level, holder.id(), shapeless, dedup);
            }
        }

        List<Candidate> ordered = new ArrayList<>(dedup.keySet());
        ordered.sort(Comparator
            .comparingInt((Candidate c) -> c.source().ordinal())
            .thenComparing(c -> itemPath(c.input()))
            .thenComparing(c -> itemPath(c.output()))
            .thenComparingInt(Candidate::inputCount)
            .thenComparingInt(Candidate::outputCount));

        ordered = pruneGainCycles(ordered);

        List<RecipeEntry> entries = new ArrayList<>(ordered.size());
        Set<String> usedIds = new HashSet<>(ordered.size() * 2);
        for (Candidate c : ordered) {
            String base = c.source().prefix() + "_" + itemPath(c.input()) + "_to_" + itemPath(c.output());
            String id = allocateUniqueId(base, c.inputCount(), c.outputCount(), usedIds);
            entries.add(new RecipeEntry(id, c.source(), c.input(), c.inputCount(), c.output(), c.outputCount()));
            metaOut.put(id, dedup.get(c));
        }
        return entries;
    }

    private static void collectStonecutterRecipe(
        ServerLevel level,
        ResourceKey<Recipe<?>> recipeKey,
        StonecutterRecipe recipe,
        Map<Candidate, LiveRecipeMeta> out
    ) {
        if (recipe.isSpecial()) return;
        Ingredient ingredient = recipe.input();
        if (ingredient.isEmpty()) return;

        LiveRecipeMeta meta = new LiveRecipeMeta(recipeKey, true, 1, 1, new boolean[]{true});
        ingredient.items().forEach(holder -> {
            Item inputItem = holder.value();
            if (!isVanillaItem(inputItem)) return;
            SingleRecipeInput input = new SingleRecipeInput(new ItemStack(inputItem));
            if (!recipe.matches(input, level)) return;
            ItemStack result = recipe.assemble(input);
            if (!isValidRecipeOutput(result) || result.getItem() == inputItem) return;
            out.putIfAbsent(new Candidate(RecipeSource.STONECUTTER, inputItem, 1, result.getItem(), result.getCount()), meta);
        });
    }

    private static void collectShapedRecipe(
        ServerLevel level,
        ResourceKey<Recipe<?>> recipeKey,
        ShapedRecipe recipe,
        Map<Candidate, LiveRecipeMeta> out
    ) {
        if (recipe.isSpecial() || recipe.placementInfo().isImpossibleToPlace()) return;

        List<Optional<Ingredient>> slots = recipe.getIngredients();
        List<Ingredient> nonEmpty = new ArrayList<>();
        for (Optional<Ingredient> opt : slots) {
            if (opt.isPresent()) {
                Ingredient ing = opt.get();
                if (ing.isEmpty()) return;
                nonEmpty.add(ing);
            }
        }
        if (nonEmpty.isEmpty()) return;

        Set<Item> common = commonVanillaItems(nonEmpty);
        if (common.isEmpty()) return;

        int width = recipe.getWidth();
        int height = recipe.getHeight();
        int inputCount = nonEmpty.size();
        boolean[] mask = new boolean[width * height];
        for (int i = 0; i < width * height; i++) {
            mask[i] = i < slots.size() && slots.get(i).isPresent();
        }
        LiveRecipeMeta meta = new LiveRecipeMeta(recipeKey, false, width, height, mask);

        for (Item inputItem : common) {
            List<ItemStack> grid = new ArrayList<>(width * height);
            for (int i = 0; i < width * height; i++) {
                grid.add(mask[i] ? new ItemStack(inputItem) : ItemStack.EMPTY);
            }
            CraftingInput ci = CraftingInput.of(width, height, grid);
            if (!matchesWithoutRemainder(recipe, ci, level)) continue;
            ItemStack result = recipe.assemble(ci);
            if (!isValidRecipeOutput(result) || result.getItem() == inputItem) continue;
            out.putIfAbsent(new Candidate(RecipeSource.CRAFTING_TABLE, inputItem, inputCount, result.getItem(), result.getCount()), meta);
        }
    }

    private static void collectShapelessRecipe(
        ServerLevel level,
        ResourceKey<Recipe<?>> recipeKey,
        ShapelessRecipe recipe,
        Map<Candidate, LiveRecipeMeta> out
    ) {
        if (recipe.isSpecial() || recipe.placementInfo().isImpossibleToPlace()) return;

        List<Ingredient> nonEmpty = recipe.placementInfo().ingredients();
        if (nonEmpty.isEmpty()) return;
        for (Ingredient ing : nonEmpty) {
            if (ing.isEmpty()) return;
        }

        Set<Item> common = commonVanillaItems(nonEmpty);
        if (common.isEmpty()) return;

        int inputCount = nonEmpty.size();
        if (inputCount > 9) return;
        int dim = inputCount <= 1 ? 1 : inputCount <= 4 ? 2 : 3;
        boolean[] mask = new boolean[dim * dim];
        for (int i = 0; i < inputCount; i++) {
            mask[i] = true;
        }
        LiveRecipeMeta meta = new LiveRecipeMeta(recipeKey, false, dim, dim, mask);

        for (Item inputItem : common) {
            List<ItemStack> grid = new ArrayList<>(dim * dim);
            for (int i = 0; i < dim * dim; i++) {
                grid.add(mask[i] ? new ItemStack(inputItem) : ItemStack.EMPTY);
            }
            CraftingInput ci = CraftingInput.of(dim, dim, grid);
            if (!matchesWithoutRemainder(recipe, ci, level)) continue;
            ItemStack result = recipe.assemble(ci);
            if (!isValidRecipeOutput(result) || result.getItem() == inputItem) continue;
            out.putIfAbsent(new Candidate(RecipeSource.CRAFTING_TABLE, inputItem, inputCount, result.getItem(), result.getCount()), meta);
        }
    }

    private static boolean revalidateLiveRecipe(ServerLevel level, RecipeEntry entry, LiveRecipeMeta meta) {
        if (level == null || entry == null || meta == null) return false;
        if (!isVanillaRecipeKey(meta.recipeKey())) return false;
        Optional<RecipeHolder<?>> holderOpt = level.getServer().getRecipeManager().byKey(meta.recipeKey());
        if (holderOpt.isEmpty()) return false;
        Recipe<?> recipe = holderOpt.get().value();
        if (meta.stonecutter()) {
            if (!(recipe instanceof StonecutterRecipe sc) || sc.isSpecial()) return false;
            SingleRecipeInput input = new SingleRecipeInput(new ItemStack(entry.input()));
            if (!sc.matches(input, level)) return false;
            ItemStack result = sc.assemble(input);
            return isValidRecipeOutput(result)
                && result.getItem() == entry.output()
                && result.getCount() == entry.outputCount();
        }
        if (!(recipe instanceof ShapedRecipe) && !(recipe instanceof ShapelessRecipe)) return false;
        CraftingRecipe cr = (CraftingRecipe) recipe;
        if (cr.isSpecial() || cr.placementInfo().isImpossibleToPlace()) return false;
        int total = meta.width() * meta.height();
        if (total <= 0 || meta.occupiedMask().length != total) return false;
        List<ItemStack> grid = new ArrayList<>(total);
        for (int i = 0; i < total; i++) {
            grid.add(meta.occupiedMask()[i] ? new ItemStack(entry.input()) : ItemStack.EMPTY);
        }
        CraftingInput ci = CraftingInput.of(meta.width(), meta.height(), grid);
        if (!matchesWithoutRemainder(cr, ci, level)) return false;
        ItemStack result = cr.assemble(ci);
        return isValidRecipeOutput(result)
            && result.getItem() == entry.output()
            && result.getCount() == entry.outputCount();
    }

    private static boolean matchesWithoutRemainder(CraftingRecipe recipe, CraftingInput ci, ServerLevel level) {
        if (!recipe.matches(ci, level)) return false;
        NonNullList<ItemStack> remaining = recipe.getRemainingItems(ci);
        for (ItemStack rem : remaining) {
            if (!rem.isEmpty()) return false;
        }
        return true;
    }

    private static Set<Item> commonVanillaItems(List<Ingredient> ingredients) {
        Set<Item> common = new LinkedHashSet<>();
        ingredients.get(0).items().forEach(h -> {
            Item item = h.value();
            if (isVanillaItem(item)) common.add(item);
        });
        for (int i = 1; i < ingredients.size() && !common.isEmpty(); i++) {
            Set<Item> next = new HashSet<>();
            ingredients.get(i).items().forEach(h -> {
                Item item = h.value();
                if (isVanillaItem(item)) next.add(item);
            });
            common.retainAll(next);
        }
        return common;
    }

    private static boolean isValidRecipeOutput(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        if (!isVanillaItem(stack.getItem())) return false;
        if (!stack.getComponentsPatch().isEmpty()) return false;
        return stack.getCount() >= 1 && stack.getCount() <= stack.getMaxStackSize();
    }

    private static boolean isVanillaItem(Item item) {
        if (item == null || item == Items.AIR) return false;
        Identifier key = BuiltInRegistries.ITEM.getKey(item);
        return key != null && "minecraft".equals(key.getNamespace());
    }

    private static String itemPath(Item item) {
        Identifier key = BuiltInRegistries.ITEM.getKey(item);
        return sanitizeIdPart(key == null ? "unknown" : key.getPath());
    }

    private static String sanitizeIdPart(String raw) {
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if ((ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9') || ch == '_') {
                sb.append(ch);
            } else if (ch >= 'A' && ch <= 'Z') {
                sb.append((char) (ch + 32));
            } else {
                sb.append('_');
            }
        }
        return sb.length() == 0 ? "item" : sb.toString();
    }

    private static String allocateUniqueId(String base, int inCount, int outCount, Set<String> usedIds) {
        if (usedIds.add(base)) return base;
        String withRatio = base + "_" + inCount + "x" + outCount;
        if (usedIds.add(withRatio)) return withRatio;
        int suffix = 2;
        while (true) {
            String candidate = withRatio + "_" + suffix;
            if (usedIds.add(candidate)) return candidate;
            suffix++;
        }
    }

    /**
     * Removes any edge participating in a cycle whose exact rational yield product exceeds 1.
     * Uses Bellman-Ford on -log(outCount / inCount) with BigInteger verification to prevent
     * floating-point false positives on exact 1:1 round-trips (e.g. 9 ingots <-> 1 block).
     */
    private static List<Candidate> pruneGainCycles(List<Candidate> input) {
        List<Candidate> edges = new ArrayList<>(input);
        int maxPrunes = edges.size();
        for (int iter = 0; iter < maxPrunes; iter++) {
            int dropIndex = findExactGainCycleEdge(edges);
            if (dropIndex < 0) break;
            edges.remove(dropIndex);
        }
        return edges;
    }

    static boolean hasExactProfitCycleForTest(List<RecipeEntry> entries) {
        if (entries == null || entries.isEmpty()) return false;
        List<Candidate> candidates = new ArrayList<>(entries.size());
        for (RecipeEntry e : entries) {
            candidates.add(new Candidate(e.source(), e.input(), e.inputCount(), e.output(), e.outputCount()));
        }
        return findExactGainCycleEdge(candidates) >= 0;
    }

    /**
     * Exact rational (BigInteger) profit-cycle detection inside each Tarjan strongly connected
     * component. Eliminates floating-point log/epsilon blind spots completely while keeping
     * exact 1:1 round-trips (e.g. 9 ingots <-> 1 block) untouched.
     */
    private static int findExactGainCycleEdge(List<Candidate> edges) {
        Map<Item, Integer> nodeIndex = new HashMap<>();
        for (Candidate e : edges) {
            nodeIndex.computeIfAbsent(e.input(), k -> nodeIndex.size());
            nodeIndex.computeIfAbsent(e.output(), k -> nodeIndex.size());
        }
        int v = nodeIndex.size();
        if (v == 0 || edges.isEmpty()) return -1;

        int eCount = edges.size();
        int[] src = new int[eCount];
        int[] dst = new int[eCount];
        @SuppressWarnings("unchecked")
        List<Integer>[] adj = new List[v];
        for (int i = 0; i < v; i++) adj[i] = new ArrayList<>();
        for (int i = 0; i < eCount; i++) {
            Candidate c = edges.get(i);
            src[i] = nodeIndex.get(c.input());
            dst[i] = nodeIndex.get(c.output());
            adj[src[i]].add(i);
        }

        // Tarjan SCC (recursive over <= ~1000 vanilla items; use explicit stacks to stay safe on large graphs).
        int[] disc = new int[v];
        int[] low = new int[v];
        int[] compId = new int[v];
        boolean[] onStack = new boolean[v];
        Arrays.fill(disc, -1);
        Arrays.fill(compId, -1);
        Deque<Integer> tarjanStack = new ArrayDeque<>();
        int[] nextIdx = new int[v];
        Deque<Integer> dfsNodes = new ArrayDeque<>();
        int timer = 0;
        int compCount = 0;
        List<List<Integer>> comps = new ArrayList<>();

        for (int start = 0; start < v; start++) {
            if (disc[start] != -1) continue;
            disc[start] = low[start] = timer++;
            tarjanStack.push(start);
            onStack[start] = true;
            dfsNodes.push(start);

            while (!dfsNodes.isEmpty()) {
                int u = dfsNodes.peek();
                if (nextIdx[u] < adj[u].size()) {
                    int edgeIdx = adj[u].get(nextIdx[u]++);
                    int w = dst[edgeIdx];
                    if (disc[w] == -1) {
                        disc[w] = low[w] = timer++;
                        tarjanStack.push(w);
                        onStack[w] = true;
                        dfsNodes.push(w);
                    } else if (onStack[w]) {
                        low[u] = Math.min(low[u], disc[w]);
                    }
                } else {
                    dfsNodes.pop();
                    if (!dfsNodes.isEmpty()) {
                        int parent = dfsNodes.peek();
                        low[parent] = Math.min(low[parent], low[u]);
                    }
                    if (low[u] == disc[u]) {
                        List<Integer> comp = new ArrayList<>();
                        while (true) {
                            int node = tarjanStack.pop();
                            onStack[node] = false;
                            compId[node] = compCount;
                            comp.add(node);
                            if (node == u) break;
                        }
                        comps.add(comp);
                        compCount++;
                    }
                }
            }
        }

        // Group internal edges by SCC.
        @SuppressWarnings("unchecked")
        List<Integer>[] sccEdges = new List[compCount];
        for (int i = 0; i < eCount; i++) {
            int cu = compId[src[i]];
            if (cu == compId[dst[i]]) {
                if (sccEdges[cu] == null) sccEdges[cu] = new ArrayList<>();
                sccEdges[cu].add(i);
            }
        }

        int[] localIdx = new int[v];
        Arrays.fill(localIdx, -1);

        for (int c = 0; c < compCount; c++) {
            List<Integer> internal = sccEdges[c];
            if (internal == null || internal.isEmpty()) continue;
            List<Integer> nodes = comps.get(c);
            int k = nodes.size();
            for (int i = 0; i < k; i++) localIdx[nodes.get(i)] = i;

            BigInteger[] num = new BigInteger[k];
            BigInteger[] den = new BigInteger[k];
            int[] prevLocal = new int[k];
            int[] prevEdge = new int[k];
            Arrays.fill(num, BigInteger.ONE);
            Arrays.fill(den, BigInteger.ONE);
            Arrays.fill(prevLocal, -1);
            Arrays.fill(prevEdge, -1);

            int lastRelaxed = -1;
            for (int pass = 0; pass < k; pass++) {
                boolean changed = false;
                lastRelaxed = -1;
                for (int edgeIdx : internal) {
                    Candidate cand = edges.get(edgeIdx);
                    int u = localIdx[src[edgeIdx]];
                    int w = localIdx[dst[edgeIdx]];
                    BigInteger candNum = num[u].multiply(BigInteger.valueOf(cand.outputCount()));
                    BigInteger candDen = den[u].multiply(BigInteger.valueOf(cand.inputCount()));
                    // Exact comparison: candNum / candDen > num[w] / den[w]
                    if (candNum.multiply(den[w]).compareTo(num[w].multiply(candDen)) > 0) {
                        BigInteger g = candNum.gcd(candDen);
                        if (!g.equals(BigInteger.ONE)) {
                            candNum = candNum.divide(g);
                            candDen = candDen.divide(g);
                        }
                        num[w] = candNum;
                        den[w] = candDen;
                        prevLocal[w] = u;
                        prevEdge[w] = edgeIdx;
                        changed = true;
                        lastRelaxed = w;
                    }
                }
                if (!changed) break;
            }

            if (lastRelaxed >= 0) {
                int cur = lastRelaxed;
                for (int i = 0; i < k; i++) {
                    if (prevLocal[cur] < 0) {
                        cur = -1;
                        break;
                    }
                    cur = prevLocal[cur];
                }
                if (cur >= 0) {
                    List<Integer> cycleEdges = new ArrayList<>();
                    Set<Integer> seen = new HashSet<>();
                    int walk = cur;
                    BigInteger pNum = BigInteger.ONE;
                    BigInteger pDen = BigInteger.ONE;
                    while (seen.add(walk)) {
                        int edgeIdx = prevEdge[walk];
                        if (edgeIdx < 0) break;
                        cycleEdges.add(edgeIdx);
                        Candidate cand = edges.get(edgeIdx);
                        pNum = pNum.multiply(BigInteger.valueOf(cand.outputCount()));
                        pDen = pDen.multiply(BigInteger.valueOf(cand.inputCount()));
                        walk = prevLocal[walk];
                        if (walk == cur) break;
                    }
                    if (pNum.compareTo(pDen) > 0 && !cycleEdges.isEmpty()) {
                        for (int n : nodes) localIdx[n] = -1;
                        return pickCycleEdgeToDrop(edges, cycleEdges);
                    }
                }
            }
            for (int n : nodes) localIdx[n] = -1;
        }
        return -1;
    }

    private static int pickCycleEdgeToDrop(List<Candidate> edges, List<Integer> cycleEdges) {
        // Prefer dropping a CRAFTING_TABLE edge with the highest single-edge ratio.
        int best = cycleEdges.get(0);
        for (int idx : cycleEdges) {
            Candidate cand = edges.get(idx);
            Candidate curBest = edges.get(best);
            boolean candCt = cand.source() == RecipeSource.CRAFTING_TABLE;
            boolean bestCt = curBest.source() == RecipeSource.CRAFTING_TABLE;
            if (candCt && !bestCt) {
                best = idx;
            } else if (candCt == bestCt) {
                long lhs = (long) cand.outputCount() * curBest.inputCount();
                long rhs = (long) curBest.outputCount() * cand.inputCount();
                if (lhs > rhs) best = idx;
            }
        }
        return best;
    }

    // -------------------------------------------------------------------------
    // Safe ingredient & player/mode guards
    // -------------------------------------------------------------------------

    static boolean isSafeIngredient(ItemStack stack, Item expected) {
        if (stack == null || stack.isEmpty() || expected == null) return false;
        if (!stack.is(expected)) return false;
        if (!isVanillaItem(stack.getItem())) return false;
        if (ServerMenu.isNavigator(stack) || CreativeGearPicker.isPicker(stack)) return false;
        if (stack.has(DataComponents.CUSTOM_DATA)) return false;
        if (!stack.getComponentsPatch().isEmpty()) return false;
        return stack.getCount() >= 1 && stack.getCount() <= stack.getMaxStackSize();
    }

    private static boolean isCurrentPlayer(ServerPlayer p) {
        return p != null && !p.isRemoved() && !p.hasDisconnected() && p.connection != null
            && p.connection.isAcceptingMessages()
            && p.level().getServer() != null
            && p.level().getServer().getPlayerList().getPlayer(p.getUUID()) == p;
    }

    private static GameModes.Mode safeMode(ServerPlayer p) {
        if (p == null) return null;
        CompoundTag root = GameModes.state(p);
        if (root.contains("active") && !(root.get("active") instanceof StringTag)) {
            return null;
        }
        try {
            return GameModes.current(p);
        } catch (IllegalStateException badMode) {
            return null;
        }
    }

    private static boolean isSafePackedPos(ServerLevel level, BlockPos pos) {
        if (level == null || pos == null) return false;
        int x = pos.getX(), y = pos.getY(), z = pos.getZ();
        if (x < -30_000_000 || x > 29_999_999 || z < -30_000_000 || z > 29_999_999 || y < -2048 || y > 2047) {
            return false;
        }
        return level.isInWorldBounds(pos);
    }

    private static boolean isAllowedModeAndGameType(GameModes.Mode mode, GameType gameType) {
        if (mode == null || gameType == null) return false;
        return switch (mode) {
            case SURVIVAL, HARDCORE -> gameType == GameType.SURVIVAL;
            case CREATIVE -> gameType == GameType.CREATIVE;
            case MINIGAMES, ADVENTURE, HUB -> false;
        };
    }

    private static boolean matchesModeDimension(GameModes.Mode mode, ServerLevel level) {
        if (mode == null || level == null) return false;
        var dim = level.dimension();
        return switch (mode) {
            case SURVIVAL -> dim.equals(Level.OVERWORLD)
                || dim.equals(Level.NETHER)
                || dim.equals(Level.END);
            case HARDCORE -> dim.identifier().toString().equals("convergence:hardcore");
            case CREATIVE -> dim.identifier().toString().equals("convergence:creative");
            case MINIGAMES, ADVENTURE, HUB -> false;
        };
    }

    private static boolean isOwnCutterMenu(ServerPlayer p) {
        return p.containerMenu instanceof CutterMenu cm && cm.isOwnedBy(p) && cm.stillValid(p);
    }

    static boolean isCutterMenu(AbstractContainerMenu menu) {
        return menu instanceof CutterMenu;
    }

    private static boolean canUseCommand(ServerPlayer p, boolean notify) {
        if (p == null || !isCurrentPlayer(p)) return false;
        if (p.isSpectator()) return false;
        if (!p.isAlive() || !ServerMenu.allowed(p)) return false;

        ServerLevel level = p.level();
        GameModes.Mode mode = safeMode(p);
        GameType gameType = p.gameMode.getGameModeForPlayer();
        if (mode == null
            || mode != GameModes.of(level)
            || !matchesModeDimension(mode, level)
            || !isAllowedModeAndGameType(mode, gameType)) {
            if (notify) refuse(p, "Workshop is available only in Survival, Hardcore, or Creative mode.");
            return false;
        }
        BlockPos pos = p.blockPosition();
        if (!isSafePackedPos(level, pos)
            || level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == null
            || !level.getWorldBorder().isWithinBounds(pos)) {
            if (notify) refuse(p, "Stand inside a loaded chunk within the world border.");
            return false;
        }
        return true;
    }

    private static boolean baseEligible(ServerPlayer p, boolean allowOpenOwnMenu, boolean notify) {
        if (!canUseCommand(p, notify)) return false;
        boolean screenOk = allowOpenOwnMenu
            ? ((isOwnCutterMenu(p) && p.containerMenu.getCarried().isEmpty()) || InfinityJourney.emptyScreen(p))
            : InfinityJourney.emptyScreen(p);
        if (!screenOk) {
            if (notify) refuse(p, "Close your open screen and clear your cursor first.");
            return false;
        }
        return true;
    }

    private static boolean canAccessBlock(ServerPlayer p, ServerLevel level, BlockPos pos) {
        if (!isSafePackedPos(level, pos)) return false;
        if (level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == null) return false;
        if (!level.getWorldBorder().isWithinBounds(pos)) return false;
        if (!level.mayInteract(p, pos) || !p.mayInteract(level, pos)) return false;
        if (!level.getBlockState(pos).is(Blocks.STONECUTTER)) return false;
        return p.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5) <= BLOCK_REACH_SQR;
    }

    private static long overworldGameTime(ServerPlayer p) {
        MinecraftServer server = p.level().getServer();
        ServerLevel ow = server != null ? server.overworld() : null;
        return ow != null ? ow.getGameTime() : p.level().getGameTime();
    }

    private static void refuse(ServerPlayer p, String message) {
        if (p == null || p.isSpectator() || !isCurrentPlayer(p)) return;
        long now = overworldGameTime(p);
        Long last = LAST_REFUSAL_TICK.get(p.getUUID());
        if (last != null && now >= last && now - last < REFUSAL_COOLDOWN_TICKS) return;
        LAST_REFUSAL_TICK.put(p.getUUID(), now);
        p.sendSystemMessage(Component.literal(capChat("Cutter · " + message)));
    }

    private static void notifyInfo(ServerPlayer p, String message, boolean overlay) {
        if (p == null || p.isSpectator() || !isCurrentPlayer(p)) return;
        String clean = "Cutter · " + message;
        p.sendSystemMessage(Component.literal(capChat(clean)));
        if (overlay) {
            QuickHudPanel.yieldHud(p);
            p.sendOverlayMessage(Component.literal(capOverlay(clean)));
        }
    }

    // -------------------------------------------------------------------------
    // Persistence: stonecutter_craft_v1, format=1, mode-keyed, strict fail-closed
    // -------------------------------------------------------------------------

    private static String modeKey(GameModes.Mode mode) {
        return mode.name().toLowerCase(Locale.ROOT);
    }

    private static ModeState readModeState(ServerPlayer p, GameModes.Mode mode) {
        CompoundTag root = GameModes.state(p);
        if (!root.contains(STATE_KEY)) {
            return new ModeState(true, true, 0L, false);
        }
        Tag raw = root.get(STATE_KEY);
        if (!(raw instanceof CompoundTag saved)) {
            return new ModeState(false, false, 0L, true);
        }
        if (!ALLOWED_TOP_KEYS.containsAll(saved.keySet())) {
            return new ModeState(false, false, 0L, true);
        }
        if (!(saved.get(FIELD_FORMAT) instanceof IntTag formatTag) || formatTag.intValue() != FORMAT_VERSION) {
            return new ModeState(false, false, 0L, true);
        }
        if (!saved.contains(FIELD_MODES)) {
            return new ModeState(true, true, 0L, false);
        }
        if (!(saved.get(FIELD_MODES) instanceof CompoundTag modes)) {
            return new ModeState(false, false, 0L, true);
        }
        // Validate every existing mode key and entry strictly before allowing any write.
        for (String key : modes.keySet()) {
            if (!ALLOWED_MODE_KEYS.contains(key)) {
                return new ModeState(false, false, 0L, true);
            }
            if (!isValidModeCompound(modes.get(key))) {
                return new ModeState(false, false, 0L, true);
            }
        }
        String key = modeKey(mode);
        if (!modes.contains(key)) {
            return new ModeState(true, true, 0L, false);
        }
        CompoundTag entry = (CompoundTag) modes.get(key);
        boolean shortcut = readBoolOrDefault(entry, FIELD_SHORTCUT, true);
        boolean feedback = readBoolOrDefault(entry, FIELD_FEEDBACK, true);
        long crafts = readCraftsOrZero(entry);
        return new ModeState(shortcut, feedback, crafts, false);
    }

    private static boolean isValidModeCompound(Tag raw) {
        if (!(raw instanceof CompoundTag entry)) return false;
        if (!ALLOWED_ENTRY_KEYS.containsAll(entry.keySet())) return false;
        if (entry.contains(FIELD_SHORTCUT)) {
            if (!(entry.get(FIELD_SHORTCUT) instanceof ByteTag b)) return false;
            byte v = b.byteValue();
            if (v != 0 && v != 1) return false;
        }
        if (entry.contains(FIELD_FEEDBACK)) {
            if (!(entry.get(FIELD_FEEDBACK) instanceof ByteTag b)) return false;
            byte v = b.byteValue();
            if (v != 0 && v != 1) return false;
        }
        if (entry.contains(FIELD_CRAFTS)) {
            Tag ct = entry.get(FIELD_CRAFTS);
            if (ct instanceof LongTag l) {
                if (l.longValue() < 0L) return false;
            } else if (ct instanceof IntTag c) {
                if (c.intValue() < 0) return false;
            } else {
                return false;
            }
        }
        return true;
    }

    private static long readCraftsOrZero(CompoundTag entry) {
        Tag ct = entry.get(FIELD_CRAFTS);
        if (ct instanceof LongTag l) return Math.max(0L, l.longValue());
        if (ct instanceof IntTag c) return Math.max(0L, (long) c.intValue());
        return 0L;
    }

    private static boolean readBoolOrDefault(CompoundTag entry, String key, boolean fallback) {
        if (!(entry.get(key) instanceof ByteTag b)) return fallback;
        return b.byteValue() == 1;
    }

    private static void stageModeState(ServerPlayer p, GameModes.Mode mode, boolean shortcut, boolean feedback, long crafts) {
        CompoundTag root = GameModes.state(p);
        CompoundTag saved = root.get(STATE_KEY) instanceof CompoundTag existing ? existing.copy() : new CompoundTag();
        saved.putInt(FIELD_FORMAT, FORMAT_VERSION);
        CompoundTag modes = saved.get(FIELD_MODES) instanceof CompoundTag existingModes ? existingModes.copy() : new CompoundTag();
        String key = modeKey(mode);
        CompoundTag entry = modes.get(key) instanceof CompoundTag existingEntry ? existingEntry.copy() : new CompoundTag();
        entry.putByte(FIELD_SHORTCUT, (byte) (shortcut ? 1 : 0));
        entry.putByte(FIELD_FEEDBACK, (byte) (feedback ? 1 : 0));
        entry.putLong(FIELD_CRAFTS, Math.max(0L, crafts));
        modes.put(key, entry);
        saved.put(FIELD_MODES, modes);
        root.put(STATE_KEY, saved);
    }

    // -------------------------------------------------------------------------
    // Atomic 1-tick virtual pre-validation & swap (slots 0..35 only)
    // -------------------------------------------------------------------------

    static Outcome craft(ServerPlayer player, String recipeId, int count, boolean allowOpenOwnMenu) {
        if (player == null || !isCurrentPlayer(player)) return Outcome.REFUSED;
        if (player.isSpectator()) return Outcome.SPECTATOR;
        if (!baseEligible(player, allowOpenOwnMenu, true)) return Outcome.REFUSED;

        if (count < 1 || count > MAX_CRAFT_COUNT) {
            refuse(player, "Count must be between 1 and " + MAX_CRAFT_COUNT + ".");
            return Outcome.REFUSED;
        }

        ServerLevel level = player.level();
        RecipeEntry entry = findRecipe(level, recipeId);
        LiveRecipeMeta meta = findMeta(level, recipeId);
        if (entry == null || meta == null) {
            refuse(player, "Unknown recipe: " + sanitize(recipeId) + ".");
            return Outcome.UNKNOWN_RECIPE;
        }
        if (Boolean.TRUE.equals(level.getGameRules().get(GameRules.LIMITED_CRAFTING))
            && !player.isCreative()
            && !player.getRecipeBook().contains(meta.recipeKey())) {
            refuse(player, "Recipe is locked by limited crafting.");
            return Outcome.REFUSED;
        }
        if (!revalidateLiveRecipe(level, entry, meta)) {
            clearRecipeCache();
            refuse(player, "Recipe changed or is no longer available.");
            return Outcome.UNKNOWN_RECIPE;
        }

        GameModes.Mode mode = safeMode(player);
        if (mode == null) {
            refuse(player, "Unable to read your current mode.");
            return Outcome.REFUSED;
        }

        ModeState state = readModeState(player, mode);
        if (state.locked()) {
            refuse(player, "Saved workshop data is locked (newer save).");
            return Outcome.LOCKED_NBT;
        }

        Inventory inv = player.getInventory();
        final long totalInput;
        final long totalOutput;
        try {
            totalInput = Math.multiplyExact((long) entry.inputCount(), (long) count);
            totalOutput = Math.multiplyExact((long) entry.outputCount(), (long) count);
        } catch (ArithmeticException overflow) {
            refuse(player, "Invalid craft quantity.");
            return Outcome.REFUSED;
        }
        if (totalInput <= 0L || totalOutput <= 0L) {
            refuse(player, "Invalid craft quantity.");
            return Outcome.REFUSED;
        }

        // Pre-scan main inventory 0..35 for oversized or unsafe matching stacks.
        long availableSafe = 0L;
        boolean sawUnsafe = false;
        for (int i = 0; i < MAIN_INVENTORY_SIZE; i++) {
            ItemStack stack = inv.getItem(i);
            if (stack.isEmpty() || !stack.is(entry.input())) continue;
            if (stack.getCount() > stack.getMaxStackSize()) {
                refuse(player, "Cannot craft while holding an oversized stack of " + itemName(entry.input()) + ".");
                return Outcome.OVERSIZED_STACK;
            }
            if (!isSafeIngredient(stack, entry.input())) {
                sawUnsafe = true;
                continue;
            }
            availableSafe += stack.getCount();
        }
        if (availableSafe < totalInput) {
            if (sawUnsafe) {
                refuse(player, "Only plain vanilla " + itemName(entry.input()) + " can be used.");
                return Outcome.UNSAFE_ITEM;
            }
            refuse(player, "Need " + totalInput + "x " + itemName(entry.input()) + " (have " + availableSafe + ").");
            return Outcome.MISSING_INPUT;
        }

        // Simulate on copied ItemStacks (BountyBoard.java:633 pattern) before touching live state.
        SimResult sim = simulateSwap(inv, entry, totalInput, totalOutput);
        if (!sim.ok()) {
            refuse(player, "Not enough inventory space for " + totalOutput + "x " + itemName(entry.output()) + ".");
            return Outcome.NO_ROOM;
        }

        // Apply exact swap across 0..35 in one tick (NEVER call Inventory.add()).
        boolean[] changed = new boolean[MAIN_INVENTORY_SIZE];
        for (int i = 0; i < MAIN_INVENTORY_SIZE; i++) {
            ItemStack next = sim.nextSlots().get(i);
            if (!ItemStack.matches(inv.getItem(i), next)) {
                inv.setItem(i, next);
                changed[i] = true;
            }
        }
        inv.setChanged();
        for (int i = 0; i < MAIN_INVENTORY_SIZE; i++) {
            if (changed[i]) {
                player.connection.send(inv.createInventoryUpdatePacket(i));
            }
        }

        long curCrafts = Math.max(0L, state.crafts());
        long nextCrafts = Long.MAX_VALUE - curCrafts < count ? Long.MAX_VALUE : curCrafts + count;
        stageModeState(player, mode, state.shortcut(), state.feedback(), nextCrafts);
        PlayerPersistence.save(player);

        if (player.containerMenu instanceof CutterMenu cm && cm.isOwnedBy(player)) {
            cm.refreshView(false);
            cm.broadcastFullState();
        } else {
            player.containerMenu.broadcastChanges();
            player.inventoryMenu.sendAllDataToRemote();
        }

        if (state.feedback() && !player.isSpectator()) {
            float pitch = entry.source() == RecipeSource.STONECUTTER ? 1.0F : 1.15F;
            player.connection.send(new ClientboundSoundPacket(
                BuiltInRegistries.SOUND_EVENT.wrapAsHolder(SoundEvents.UI_STONECUTTER_TAKE_RESULT),
                SoundSource.PLAYERS,
                player.getX(), player.getY(), player.getZ(),
                0.5F, pitch, player.getRandom().nextLong()));
            String msg = "Crafted " + totalOutput + "x " + itemName(entry.output())
                + " · " + entry.source().label()
                + " · -" + totalInput + "x " + itemName(entry.input());
            notifyInfo(player, msg, true);
        }
        return Outcome.CRAFTED;
    }

    private static boolean isPlainStack(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        if (!isVanillaItem(stack.getItem())) return false;
        if (ServerMenu.isNavigator(stack) || CreativeGearPicker.isPicker(stack)) return false;
        if (stack.has(DataComponents.CUSTOM_DATA)) return false;
        if (!stack.getComponentsPatch().isEmpty()) return false;
        return stack.getCount() >= 1 && stack.getCount() <= stack.getMaxStackSize();
    }

    private static SimResult simulateSwap(Inventory inv, RecipeEntry entry, long totalInput, long totalOutput) {
        List<ItemStack> slots = new ArrayList<>(MAIN_INVENTORY_SIZE);
        for (int i = 0; i < MAIN_INVENTORY_SIZE; i++) {
            slots.add(inv.getItem(i).copy());
        }

        // Remove exact input from safe plain matching stacks in 0..35, smallest stacks first
        // to free maximum inventory slots on full inventories (tie-break by slot index).
        List<Integer> inputSlots = new ArrayList<>();
        for (int i = 0; i < MAIN_INVENTORY_SIZE; i++) {
            if (isSafeIngredient(slots.get(i), entry.input())) {
                inputSlots.add(i);
            }
        }
        inputSlots.sort(Comparator
            .comparingInt((Integer i) -> slots.get(i).getCount())
            .thenComparingInt(Integer::intValue));

        long remainingIn = totalInput;
        for (int idx : inputSlots) {
            if (remainingIn <= 0L) break;
            ItemStack s = slots.get(idx);
            long take = Math.min(remainingIn, s.getCount());
            int left = s.getCount() - (int) take;
            slots.set(idx, left <= 0 ? ItemStack.EMPTY : s.copyWithCount(left));
            remainingIn -= take;
        }
        if (remainingIn > 0L) {
            return new SimResult(false, slots);
        }

        // Place output into post-consumption 0..35: merge into matching plain stacks first, then empty slots.
        ItemStack template = new ItemStack(entry.output(), 1);
        int templateMax = template.getMaxStackSize();
        if (templateMax <= 0) {
            return new SimResult(false, slots);
        }

        long remainingOut = totalOutput;
        for (int i = 0; i < MAIN_INVENTORY_SIZE && remainingOut > 0L; i++) {
            ItemStack s = slots.get(i);
            if (s.isEmpty() || !isPlainStack(s) || !ItemStack.isSameItemSameComponents(s, template)) continue;
            int max = Math.min(s.getMaxStackSize(), templateMax);
            if (s.getCount() >= max) continue;
            long add = Math.min(remainingOut, (long) (max - s.getCount()));
            slots.set(i, s.copyWithCount(s.getCount() + (int) add));
            remainingOut -= add;
        }
        for (int i = 0; i < MAIN_INVENTORY_SIZE && remainingOut > 0L; i++) {
            if (!slots.get(i).isEmpty()) continue;
            long add = Math.min(remainingOut, (long) templateMax);
            slots.set(i, template.copyWithCount((int) add));
            remainingOut -= add;
        }

        return new SimResult(remainingOut == 0L, slots);
    }

    private static final class InventorySummary {
        final int emptySlots;
        final Set<Item> oversizedItems;
        final Map<Item, long[]> safeInputPrefixSums;
        final Map<Item, Long> plainOutputMergeRoom;

        InventorySummary(
            int emptySlots,
            Set<Item> oversizedItems,
            Map<Item, long[]> safeInputPrefixSums,
            Map<Item, Long> plainOutputMergeRoom
        ) {
            this.emptySlots = emptySlots;
            this.oversizedItems = oversizedItems;
            this.safeInputPrefixSums = safeInputPrefixSums;
            this.plainOutputMergeRoom = plainOutputMergeRoom;
        }

        long safeTotal(Item item) {
            long[] prefix = safeInputPrefixSums.get(item);
            return (prefix == null || prefix.length == 0) ? 0L : prefix[prefix.length - 1];
        }

        int freedSlots(Item item, long totalIn) {
            long[] prefix = safeInputPrefixSums.get(item);
            if (prefix == null) return 0;
            int freed = 0;
            for (long p : prefix) {
                if (p <= totalIn) freed++;
                else break;
            }
            return freed;
        }

        long outputMergeRoom(Item item) {
            return plainOutputMergeRoom.getOrDefault(item, 0L);
        }
    }

    private static InventorySummary summarizeInventory(Inventory inv) {
        int emptySlots = 0;
        Set<Item> oversizedItems = new HashSet<>();
        Map<Item, List<Integer>> safeCounts = new HashMap<>();
        Map<Item, Long> plainOutputMergeRoom = new HashMap<>();

        for (int i = 0; i < MAIN_INVENTORY_SIZE; i++) {
            ItemStack s = inv.getItem(i);
            if (s.isEmpty()) {
                emptySlots++;
                continue;
            }
            Item item = s.getItem();
            int max = s.getMaxStackSize();
            if (s.getCount() > max) {
                oversizedItems.add(item);
                continue;
            }
            if (!isPlainStack(s)) continue;
            safeCounts.computeIfAbsent(item, k -> new ArrayList<>()).add(s.getCount());
            if (s.getCount() < max) {
                plainOutputMergeRoom.merge(item, (long) (max - s.getCount()), Long::sum);
            }
        }

        Map<Item, long[]> prefixSums = new HashMap<>(safeCounts.size());
        for (Map.Entry<Item, List<Integer>> e : safeCounts.entrySet()) {
            List<Integer> list = e.getValue();
            // Match simulateSwap smallest-stack-first consumption order for exact freed-slot parity.
            list.sort(Integer::compare);
            long[] prefix = new long[list.size()];
            long running = 0L;
            for (int i = 0; i < list.size(); i++) {
                running += list.get(i);
                prefix[i] = running;
            }
            prefixSums.put(e.getKey(), prefix);
        }
        return new InventorySummary(emptySlots, oversizedItems, prefixSums, plainOutputMergeRoom);
    }

    static int maxBatchCraftable(InventorySummary summary, RecipeEntry entry, int cap) {
        if (summary == null || entry == null || cap <= 0) return 0;
        if (summary.oversizedItems.contains(entry.input())) return 0;
        if (entry.input() == entry.output()) return 0;
        int outMax = entry.output().getDefaultMaxStackSize();
        if (outMax <= 0) return 0;

        long safeInput = summary.safeTotal(entry.input());
        int byInput = (int) Math.min(cap, safeInput / entry.inputCount());
        if (byInput <= 0) return 0;

        long outMergeRoom = summary.outputMergeRoom(entry.output());
        for (int k = byInput; k >= 1; k--) {
            final long totalIn;
            final long totalOut;
            try {
                totalIn = Math.multiplyExact((long) entry.inputCount(), (long) k);
                totalOut = Math.multiplyExact((long) entry.outputCount(), (long) k);
            } catch (ArithmeticException overflow) {
                continue;
            }
            int freed = summary.freedSlots(entry.input(), totalIn);
            long capacity;
            try {
                capacity = Math.addExact(
                    outMergeRoom,
                    Math.multiplyExact((long) (summary.emptySlots + freed), (long) outMax)
                );
            } catch (ArithmeticException overflow) {
                capacity = Long.MAX_VALUE;
            }
            if (totalOut <= capacity) {
                return k;
            }
        }
        return 0;
    }

    private static int maxBatchCraftable(ServerPlayer player, RecipeEntry entry, int cap) {
        if (player == null || entry == null || cap <= 0) return 0;
        return maxBatchCraftable(summarizeInventory(player.getInventory()), entry, cap);
    }

    static int maxBatchCraftableForTest(ServerPlayer player, RecipeEntry entry, int cap) {
        return maxBatchCraftable(player, entry, cap);
    }

    private static String itemName(Item item) {
        return sanitize(item.getName(new ItemStack(item)).getString());
    }

    // -------------------------------------------------------------------------
    // Preferences (idempotent — skip PlayerPersistence.save on no-op!)
    // -------------------------------------------------------------------------

    private static boolean setPreference(ServerPlayer p, boolean isShortcut, boolean value, boolean refreshOwnMenu) {
        if (!baseEligible(p, true, true)) return false;
        GameModes.Mode mode = safeMode(p);
        if (mode == null) return false;
        ModeState state = readModeState(p, mode);
        if (state.locked()) {
            refuse(p, "Saved workshop data is locked (newer save).");
            return false;
        }
        boolean current = isShortcut ? state.shortcut() : state.feedback();
        String label = isShortcut ? "Shortcut" : "Feedback";
        if (current == value) {
            notifyInfo(p, label + " is already " + (value ? "ON" : "OFF") + " · no changes saved", false);
            return true;
        }
        boolean nextShortcut = isShortcut ? value : state.shortcut();
        boolean nextFeedback = isShortcut ? state.feedback() : value;
        stageModeState(p, mode, nextShortcut, nextFeedback, state.crafts());
        PlayerPersistence.save(p);
        if (refreshOwnMenu && p.containerMenu instanceof CutterMenu cm && cm.isOwnedBy(p)) {
            cm.refreshView(false);
            cm.sendAllDataToRemote();
        }
        notifyInfo(p, label + ": " + (value ? "ON" : "OFF") + " · " + mode.name(), false);
        return true;
    }

    private static boolean togglePreference(ServerPlayer p, boolean isShortcut, boolean refreshOwnMenu) {
        if (!baseEligible(p, true, true)) return false;
        GameModes.Mode mode = safeMode(p);
        if (mode == null) return false;
        ModeState state = readModeState(p, mode);
        if (state.locked()) {
            refuse(p, "Saved workshop data is locked (newer save).");
            return false;
        }
        boolean next = isShortcut ? !state.shortcut() : !state.feedback();
        return setPreference(p, isShortcut, next, refreshOwnMenu);
    }

    private static boolean showPreferenceStatus(ServerPlayer p, boolean isShortcut) {
        if (!canUseCommand(p, true)) return false;
        GameModes.Mode mode = safeMode(p);
        if (mode == null) {
            notifyInfo(p, "Unable to read current mode.", false);
            return false;
        }
        ModeState state = readModeState(p, mode);
        String label = isShortcut ? "Shortcut" : "Feedback";
        if (state.locked()) {
            notifyInfo(p, label + ": Locked (newer save) · " + mode.name(), false);
            return true;
        }
        boolean value = isShortcut ? state.shortcut() : state.feedback();
        notifyInfo(p, label + ": " + (value ? "ON" : "OFF") + " · " + mode.name(), false);
        return true;
    }

    private static boolean showStatus(ServerPlayer p) {
        if (!canUseCommand(p, true)) return false;
        GameModes.Mode mode = safeMode(p);
        if (mode == null) {
            notifyInfo(p, "Mode: Unknown · Workshop unavailable.", false);
            return false;
        }
        ModeState state = readModeState(p, mode);
        if (state.locked()) {
            notifyInfo(p, "Mode: " + mode.name() + " · Status: Locked (newer save)", false);
            return true;
        }
        List<RecipeEntry> all = recipes(p.level());
        int scCount = 0;
        int ctCount = 0;
        for (RecipeEntry r : all) {
            if (r.source() == RecipeSource.STONECUTTER) scCount++;
            else ctCount++;
        }
        notifyInfo(p, "Mode: " + mode.name()
            + " · Shortcut: " + (state.shortcut() ? "ON" : "OFF")
            + " · Feedback: " + (state.feedback() ? "ON" : "OFF")
            + " · Crafts: " + state.crafts()
            + " · Recipes: " + scCount + " Stonecutter, " + ctCount + " Crafting Table", false);
        return true;
    }

    private static boolean showHelp(ServerPlayer p) {
        if (!canUseCommand(p, true)) return false;
        notifyInfo(p, "/cutter · menu [hand|stonecutter|crafting] · list [tab] [page] · craft <recipe> [1-"
            + MAX_CRAFT_COUNT + "] · status · shortcut <on|off|status> · feedback <on|off|status> · toggle <shortcut|feedback>"
            + " · Sources: [Stonecutter] & [Crafting Table]", false);
        return true;
    }

    // -------------------------------------------------------------------------
    // Tab filtering & listing
    // -------------------------------------------------------------------------

    private static String normalizeTab(ServerPlayer p, String rawTab) {
        if (rawTab != null) {
            String lower = rawTab.toLowerCase(Locale.ROOT);
            if (TAB_HAND.equals(lower) || TAB_STONECUTTER.equals(lower) || TAB_CRAFTING.equals(lower)) {
                return lower;
            }
        }
        ItemStack mainHand = p.getMainHandItem();
        if (!mainHand.isEmpty() && isPlainStack(mainHand) && !filterRecipes(p, TAB_HAND).isEmpty()) {
            return TAB_HAND;
        }
        return TAB_STONECUTTER;
    }

    private static List<RecipeEntry> filterRecipes(ServerPlayer p, String tab) {
        List<RecipeEntry> all = recipes(p.level());
        if (TAB_STONECUTTER.equals(tab)) {
            List<RecipeEntry> out = new ArrayList<>();
            for (RecipeEntry r : all) {
                if (r.source() == RecipeSource.STONECUTTER) out.add(r);
            }
            return out;
        }
        if (TAB_CRAFTING.equals(tab)) {
            List<RecipeEntry> out = new ArrayList<>();
            for (RecipeEntry r : all) {
                if (r.source() == RecipeSource.CRAFTING_TABLE) out.add(r);
            }
            return out;
        }
        // TAB_HAND: recipes matching player's held plain item first, else any recipe craftable from 0..35.
        ItemStack held = p.getMainHandItem();
        if (!held.isEmpty() && isPlainStack(held)) {
            Item heldItem = held.getItem();
            List<RecipeEntry> byHand = new ArrayList<>();
            for (RecipeEntry r : all) {
                if (r.input() == heldItem) byHand.add(r);
            }
            if (!byHand.isEmpty()) return byHand;
        }
        Inventory inv = p.getInventory();
        Map<Item, Integer> safeCounts = new HashMap<>();
        Set<Item> oversized = new HashSet<>();
        for (int i = 0; i < MAIN_INVENTORY_SIZE; i++) {
            ItemStack s = inv.getItem(i);
            if (s.isEmpty()) continue;
            if (s.getCount() > s.getMaxStackSize()) {
                oversized.add(s.getItem());
                continue;
            }
            if (isPlainStack(s)) {
                safeCounts.merge(s.getItem(), s.getCount(), Integer::sum);
            }
        }
        List<RecipeEntry> craftable = new ArrayList<>();
        for (RecipeEntry r : all) {
            if (oversized.contains(r.input())) continue;
            if (safeCounts.getOrDefault(r.input(), 0) >= r.inputCount()) {
                craftable.add(r);
            }
        }
        return craftable;
    }

    private static String tabDisplayName(String tab) {
        return switch (tab) {
            case TAB_HAND -> "Hand";
            case TAB_CRAFTING -> "Crafting Table";
            default -> "Stonecutter";
        };
    }

    private static boolean listRecipes(ServerPlayer p, String requestedTab, int page) {
        if (!canUseCommand(p, true)) return false;
        String tab = normalizeTab(p, requestedTab);
        List<RecipeEntry> list = filterRecipes(p, tab);
        if (list.isEmpty()) {
            notifyInfo(p, "No recipes in " + tabDisplayName(tab) + " view.", false);
            return true;
        }
        int totalPages = Math.max(1, (list.size() + LIST_PAGE_SIZE - 1) / LIST_PAGE_SIZE);
        int clampedPage = Math.max(1, Math.min(page, totalPages));
        int start = (clampedPage - 1) * LIST_PAGE_SIZE;
        int end = Math.min(list.size(), start + LIST_PAGE_SIZE);
        notifyInfo(p, tabDisplayName(tab) + " · Page " + clampedPage + "/" + totalPages + " (" + list.size() + " recipes)", false);
        for (int i = start; i < end; i++) {
            RecipeEntry r = list.get(i);
            String line = "[" + r.source().label() + "] " + r.id()
                + " · " + r.inputCount() + "x " + itemName(r.input())
                + " -> " + r.outputCount() + "x " + itemName(r.output());
            p.sendSystemMessage(Component.literal(capChat(line)));
        }
        return true;
    }

    // -------------------------------------------------------------------------
    // Optional Stonecutter sneak-click (empty main hand only)
    // -------------------------------------------------------------------------

    static InteractionResult onUseBlock(Player player, Level world, InteractionHand hand, BlockHitResult hit) {
        if (!(player instanceof ServerPlayer sp) || !(world instanceof ServerLevel level)) {
            return InteractionResult.PASS;
        }
        // Fabric UseBlockCallback runs before vanilla's spectator check: bail out silently first.
        if (sp.isSpectator() || !sp.isAlive()) {
            return InteractionResult.PASS;
        }
        if (hand != InteractionHand.MAIN_HAND
            || !sp.isShiftKeyDown()
            || !sp.getMainHandItem().isEmpty()
            || !sp.getOffhandItem().isEmpty()) {
            return InteractionResult.PASS;
        }
        BlockPos pos = hit.getBlockPos();
        if (!canAccessBlock(sp, level, pos)) {
            return InteractionResult.PASS;
        }
        if (!baseEligible(sp, false, false)) {
            return InteractionResult.PASS;
        }
        GameModes.Mode mode = safeMode(sp);
        if (mode == null) return InteractionResult.PASS;
        ModeState state = readModeState(sp, mode);
        if (state.locked() || !state.shortcut()) {
            return InteractionResult.PASS;
        }
        boolean opened = openMenuInternal(sp, null, pos);
        return opened ? InteractionResult.SUCCESS : InteractionResult.PASS;
    }

    // -------------------------------------------------------------------------
    // Guarded 27-slot CutterMenu (updated in place, Bedrock/Geyser safe)
    // -------------------------------------------------------------------------

    static boolean openMenu(ServerPlayer player, String initialTab) {
        return openMenuInternal(player, initialTab, null);
    }

    private static boolean openMenuInternal(ServerPlayer player, String initialTab, BlockPos blockPos) {
        if (player == null || !isCurrentPlayer(player) || player.isSpectator()) return false;
        if (!baseEligible(player, false, true)) return false;

        GameModes.Mode mode = safeMode(player);
        if (mode == null) return false;
        ModeState state = readModeState(player, mode);
        if (state.locked()) {
            refuse(player, "Saved workshop data is locked (newer save).");
            return false;
        }
        if (blockPos != null && !canAccessBlock(player, player.level(), blockPos)) {
            refuse(player, "Cannot access that stonecutter from here.");
            return false;
        }

        String tab = normalizeTab(player, initialTab);
        Component title = Component.literal("Workshop");
        player.openMenu(new SimpleMenuProvider(
            (syncId, inv, who) -> new CutterMenu(syncId, inv, player, mode, tab, blockPos),
            title));
        return isOwnCutterMenu(player);
    }

    private static ItemStack makeIcon(Item item, int count, String title, List<String> loreLines) {
        int safeCount = Math.max(1, Math.min(count, item.getDefaultMaxStackSize()));
        ItemStack stack = new ItemStack(item, safeCount);
        stack.set(DataComponents.CUSTOM_NAME, Component.literal(capChat(title)));
        if (loreLines != null && !loreLines.isEmpty()) {
            List<Component> lines = new ArrayList<>(loreLines.size());
            for (String line : loreLines) {
                lines.add(Component.literal(capChat(line)));
            }
            stack.set(DataComponents.LORE, new ItemLore(lines));
        }
        return stack;
    }

    private static final class CutterMenu extends ChestMenu {
        private final ServerPlayer owner;
        private final ServerGamePacketListenerImpl ownerConnection;
        private final ServerLevel world;
        private final GameModes.Mode mode;
        private final BlockPos blockPos;
        private final SimpleContainer chest;

        private String tab;
        private int page;
        private int totalFiltered = 0;
        private int totalPages = 1;
        private int batchMode = 1;
        private long viewRevision = 0L;
        private int armedSlot = -1;
        private String armedRecipeId = null;
        private int armedCount = 0;
        private long armedRevision = -1L;
        private List<RecipeEntry> displayed = new ArrayList<>();

        private void disarm() {
            armedSlot = -1;
            armedRecipeId = null;
            armedCount = 0;
            armedRevision = -1L;
        }

        CutterMenu(int containerId, Inventory playerInventory, ServerPlayer owner,
                   GameModes.Mode mode, String initialTab, BlockPos blockPos) {
            this(containerId, playerInventory, new SimpleContainer(MENU_SIZE), owner, mode, initialTab, blockPos);
        }

        private CutterMenu(int containerId, Inventory playerInventory, SimpleContainer chest,
                           ServerPlayer owner, GameModes.Mode mode, String initialTab, BlockPos blockPos) {
            super(MenuType.GENERIC_9x3, containerId, playerInventory, chest, 3);
            this.owner = owner;
            this.ownerConnection = owner.connection;
            this.world = owner.level();
            this.mode = mode;
            this.blockPos = blockPos;
            this.chest = chest;
            this.tab = initialTab;
            this.page = 0;
            refreshView(true);
        }

        boolean isOwnedBy(ServerPlayer player) {
            return player == owner && owner.connection == ownerConnection;
        }

        @Override
        public boolean stillValid(Player player) {
            if (player != owner || owner.containerMenu != this || owner.connection != ownerConnection) return false;
            if (owner.level() != world || !canUseCommand(owner, false)) return false;
            if (safeMode(owner) != mode) return false;
            if (blockPos != null && !canAccessBlock(owner, world, blockPos)) return false;
            return true;
        }

        @Override
        public ItemStack quickMoveStack(Player player, int index) {
            return ItemStack.EMPTY;
        }

        @Override
        public boolean canTakeItemForPickAll(ItemStack stack, Slot slot) {
            return false;
        }

        @Override
        public boolean canDragTo(Slot slot) {
            return false;
        }

        @Override
        public void setSelectedBundleItemIndex(int slotId, int selectedItemIndex) {
            // No-op: workshop menu contains virtual icons only.
        }

        @Override
        public void clicked(int slot, int button, ContainerInput action, Player player) {
            if (player != owner || owner.containerMenu != this || owner.connection != ownerConnection) {
                return;
            }
            if (!stillValid(player)) {
                owner.closeContainer();
                return;
            }
            if (!getCarried().isEmpty()
                || (action != ContainerInput.PICKUP && action != ContainerInput.QUICK_MOVE)
                || button != 0
                || slot < 0 || slot >= MENU_SIZE) {
                resetQuickCraft();
                broadcastFullState();
                return;
            }

            if (slot < RECIPE_SLOTS_PER_PAGE) {
                if (slot >= displayed.size()) {
                    disarm();
                    resetQuickCraft();
                    broadcastFullState();
                    return;
                }
                RecipeEntry clicked = displayed.get(slot);
                if (clicked == null) {
                    disarm();
                    resetQuickCraft();
                    broadcastFullState();
                    return;
                }
                // Re-validate dynamically against the live RecipeManager to block stale selections.
                RecipeEntry live = findRecipe(world, clicked.id());
                if (live == null || !live.equals(clicked)) {
                    disarm();
                    refuse(owner, "Recipe changed or is no longer available. View refreshed.");
                    refreshView(false);
                    resetQuickCraft();
                    broadcastFullState();
                    return;
                }
                int craftCount = 1;
                if (action == ContainerInput.QUICK_MOVE) {
                    int shiftCap = Math.max(QUICK_MOVE_BATCH, batchMode);
                    int batch = maxBatchCraftable(owner, live, shiftCap);
                    craftCount = batch > 0 ? batch : 1;
                } else if (batchMode > 1) {
                    int batch = maxBatchCraftable(owner, live, batchMode);
                    craftCount = batch > 0 ? batch : 1;
                }
                boolean confirmed = slot == armedSlot
                    && live.id().equals(armedRecipeId)
                    && craftCount == armedCount
                    && viewRevision == armedRevision;
                if (!confirmed) {
                    armedSlot = slot;
                    armedRecipeId = live.id();
                    armedCount = craftCount;
                    armedRevision = viewRevision;
                    refreshView(false);
                    broadcastFullState();
                    return;
                }
                disarm();
                Outcome outcome = craft(owner, live.id(), craftCount, true);
                if (outcome != Outcome.CRAFTED) {
                    refreshView(false);
                    resetQuickCraft();
                    broadcastFullState();
                }
                return;
            }

            switch (slot) {
                case SLOT_TAB_HAND -> {
                    tab = TAB_HAND;
                    page = 0;
                    viewRevision++;
                    disarm();
                    refreshView(true);
                    broadcastFullState();
                }
                case SLOT_TAB_STONECUTTER -> {
                    tab = TAB_STONECUTTER;
                    page = 0;
                    viewRevision++;
                    disarm();
                    refreshView(true);
                    broadcastFullState();
                }
                case SLOT_TAB_CRAFTING -> {
                    tab = TAB_CRAFTING;
                    page = 0;
                    viewRevision++;
                    disarm();
                    refreshView(true);
                    broadcastFullState();
                }
                case SLOT_PREV -> {
                    if (page <= 0) {
                        broadcastFullState();
                        return;
                    }
                    page--;
                    viewRevision++;
                    disarm();
                    refreshView(true);
                    broadcastFullState();
                }
                case SLOT_NEXT -> {
                    List<RecipeEntry> list = filterRecipes(owner, tab);
                    int nextTotalPages = Math.max(1, (list.size() + RECIPE_SLOTS_PER_PAGE - 1) / RECIPE_SLOTS_PER_PAGE);
                    if (page + 1 >= nextTotalPages) {
                        broadcastFullState();
                        return;
                    }
                    page++;
                    viewRevision++;
                    disarm();
                    refreshView(true);
                    broadcastFullState();
                }
                case SLOT_STATUS -> {
                    batchMode = switch (batchMode) {
                        case 1 -> QUICK_MOVE_BATCH;
                        case QUICK_MOVE_BATCH -> MAX_CRAFT_COUNT;
                        default -> 1;
                    };
                    viewRevision++;
                    disarm();
                    refreshView(false);
                    broadcastFullState();
                }
                case SLOT_SHORTCUT -> {
                    togglePreference(owner, true, false);
                    refreshView(false);
                    broadcastFullState();
                }
                case SLOT_FEEDBACK -> {
                    togglePreference(owner, false, false);
                    refreshView(false);
                    broadcastFullState();
                }
                case SLOT_CLOSE -> {
                    disarm();
                    owner.closeContainer();
                }
                default -> {
                    resetQuickCraft();
                    broadcastFullState();
                }
            }
        }

        void refreshView(boolean refilter) {
            if (refilter) {
                viewRevision++;
                disarm();
                List<RecipeEntry> filtered = filterRecipes(owner, tab);
                totalFiltered = filtered.size();
                totalPages = Math.max(1, (totalFiltered + RECIPE_SLOTS_PER_PAGE - 1) / RECIPE_SLOTS_PER_PAGE);
                if (page >= totalPages) page = totalPages - 1;
                if (page < 0) page = 0;

                int start = page * RECIPE_SLOTS_PER_PAGE;
                int end = Math.min(totalFiltered, start + RECIPE_SLOTS_PER_PAGE);
                displayed = start < end ? new ArrayList<>(filtered.subList(start, end)) : new ArrayList<>();
            } else {
                // Keep displayed slots pinned across crafts/toggles/refusals so rapid double-clicks
                // never hit a newly substituted recipe; drop only entries removed by a data-pack reload.
                for (int i = 0; i < displayed.size(); i++) {
                    RecipeEntry pinned = displayed.get(i);
                    if (pinned == null) continue;
                    RecipeEntry live = findRecipe(world, pinned.id());
                    if (live == null || !live.equals(pinned)) {
                        displayed.set(i, null);
                        if (i == armedSlot) disarm();
                    }
                }
            }

            InventorySummary summary = summarizeInventory(owner.getInventory());
            for (int i = 0; i < RECIPE_SLOTS_PER_PAGE; i++) {
                RecipeEntry entry = i < displayed.size() ? displayed.get(i) : null;
                if (entry == null) {
                    chest.setItem(i, ItemStack.EMPTY);
                    continue;
                }
                int ready = maxBatchCraftable(summary, entry, MAX_CRAFT_COUNT);
                int targetQty = batchMode == 1 ? 1 : (ready > 0 ? Math.min(batchMode, ready) : 1);
                long previewIn = (long) entry.inputCount() * (long) targetQty;
                long previewOut = (long) entry.outputCount() * (long) targetQty;
                boolean isArmed = i == armedSlot
                    && entry.id().equals(armedRecipeId)
                    && viewRevision == armedRevision;
                String title = itemName(entry.output()) + " x" + previewOut;
                String readyLine;
                if (ready > 0) {
                    readyLine = "Ready: " + ready + "x · Batch: " + batchMode + "x";
                } else if (summary.oversizedItems.contains(entry.input())) {
                    readyLine = "Split oversized " + itemName(entry.input()) + " stack";
                } else if (summary.safeTotal(entry.input()) < entry.inputCount()) {
                    readyLine = "Need " + entry.inputCount() + "x " + itemName(entry.input());
                } else {
                    int outMax = entry.output().getDefaultMaxStackSize();
                    long cap1 = summary.outputMergeRoom(entry.output())
                        + (long) (summary.emptySlots + summary.freedSlots(entry.input(), entry.inputCount())) * outMax;
                    long deficit = Math.max(1L, entry.outputCount() - cap1);
                    long slotsNeeded = (deficit + outMax - 1L) / outMax;
                    readyLine = "Ready: 0x · Needs " + slotsNeeded + " more inventory slot(s)";
                }
                List<String> lore = List.of(
                    "[" + entry.source().label() + "] · " + (isArmed
                        ? "ARMED · Tap again to craft " + armedCount + "x"
                        : "Tap to arm · 2nd tap crafts"),
                    "Costs " + previewIn + "x " + itemName(entry.input()) + " -> " + previewOut + "x " + itemName(entry.output()),
                    "ID: " + entry.id(),
                    readyLine
                );
                ItemStack icon = makeIcon(entry.output(), entry.outputCount(), title, lore);
                if (isArmed) {
                    icon.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true);
                }
                chest.setItem(i, icon);
            }

            ModeState state = readModeState(owner, mode);
            String scStatus = state.locked() ? "Locked (newer save)" : (state.shortcut() ? "ON" : "OFF");
            String fbStatus = state.locked() ? "Locked (newer save)" : (state.feedback() ? "ON" : "OFF");
            boolean canPrev = page > 0;
            boolean canNext = page + 1 < totalPages;

            chest.setItem(SLOT_TAB_HAND, makeIcon(Items.BOOK, 1,
                "Tab: Hand" + (TAB_HAND.equals(tab) ? " (Active)" : ""),
                List.of("Show recipes for your held plain item or inventory.")));
            chest.setItem(SLOT_TAB_STONECUTTER, makeIcon(Items.STONECUTTER, 1,
                "Tab: Stonecutter" + (TAB_STONECUTTER.equals(tab) ? " (Active)" : ""),
                List.of("Source: Stonecutter recipes from server RecipeManager.")));
            chest.setItem(SLOT_TAB_CRAFTING, makeIcon(Items.CRAFTING_TABLE, 1,
                "Tab: Crafting Table" + (TAB_CRAFTING.equals(tab) ? " (Active)" : ""),
                List.of("Source: Single-ingredient Crafting Table recipes.")));
            chest.setItem(SLOT_PREV, makeIcon(
                canPrev ? Items.ARROW : Items.STAINED_GLASS_PANE.pick(DyeColor.GRAY), 1,
                canPrev ? "Prev Page" : "Prev Page (Start)",
                List.of("Page " + (page + 1) + " of " + totalPages)));
            chest.setItem(SLOT_STATUS, makeIcon(Items.PAPER, batchMode,
                "Batch: " + batchMode + "x · Tap to Cycle",
                List.of(
                    "Tap to cycle: 1x -> " + QUICK_MOVE_BATCH + "x -> " + MAX_CRAFT_COUNT + "x",
                    "Workshop · " + tabDisplayName(tab) + " · Mode: " + mode.name(),
                    "Page: " + (page + 1) + "/" + totalPages + " · " + totalFiltered + " recipes",
                    "Shortcut: " + scStatus + " · Feedback: " + fbStatus,
                    state.locked() ? "Status: Locked (newer save)" : "Crafts: " + state.crafts()
                )));
            chest.setItem(SLOT_NEXT, makeIcon(
                canNext ? Items.ARROW : Items.STAINED_GLASS_PANE.pick(DyeColor.GRAY), 1,
                canNext ? "Next Page" : "Next Page (End)",
                List.of("Page " + (page + 1) + " of " + totalPages)));
            chest.setItem(SLOT_SHORTCUT, makeIcon(
                !state.locked() && state.shortcut() ? Items.DYE.pick(DyeColor.LIME) : Items.DYE.pick(DyeColor.GRAY), 1,
                "Shortcut: " + scStatus,
                List.of("Sneak + right-click a stonecutter with empty hand.")));
            chest.setItem(SLOT_FEEDBACK, makeIcon(
                !state.locked() && state.feedback() ? Items.DYE.pick(DyeColor.LIME) : Items.DYE.pick(DyeColor.GRAY), 1,
                "Feedback: " + fbStatus,
                List.of("Show confirmation after crafting.")));
            chest.setItem(SLOT_CLOSE, makeIcon(Items.BARRIER, 1,
                "Close",
                List.of("Close the workshop menu.")));
            chest.setChanged();
        }
    }

    // -------------------------------------------------------------------------
    // Commands: /cutter (Java & Bedrock/Geyser friendly)
    // -------------------------------------------------------------------------

    private static final SuggestionProvider<CommandSourceStack> TAB_SUGGESTIONS = SuggestionProviders.serverOnly((server, ctx, builder) ->
        SuggestionContext.suggest(List.of(TAB_HAND, TAB_STONECUTTER, TAB_CRAFTING), builder));

    private static final SuggestionProvider<CommandSourceStack> RECIPE_SUGGESTIONS = SuggestionProviders.serverOnly((server, ctx, builder) -> {
        if (!(ctx.getSource().entity() instanceof ServerPlayer player) || !canUseCommand(player, false)) return builder.buildFuture();
        Set<String> ordered = new LinkedHashSet<>();
        for (RecipeEntry r : filterRecipes(player, TAB_HAND)) {
            ordered.add(r.id());
        }
        for (RecipeEntry r : recipes(player.level())) {
            ordered.add(r.id());
        }
        return SuggestionContext.suggest(ordered, builder);
    });

    private static void registerCommands(CommandDispatcher<CommandSourceStack> dispatcher) {
        LiteralArgumentBuilder<CommandSourceStack> root = Commands.literal("cutter")
            .executes(ctx -> {
                ServerPlayer p = ctx.getSource().getPlayer();
                if (p == null) return 0;
                return openMenu(p, null) ? 1 : 0;
            })
            .then(Commands.literal("help")
                .executes(ctx -> {
                    ServerPlayer p = ctx.getSource().getPlayer();
                    if (p == null) return 0;
                    return showHelp(p) ? 1 : 0;
                }))
            .then(Commands.literal("menu")
                .executes(ctx -> {
                    ServerPlayer p = ctx.getSource().getPlayer();
                    if (p == null) return 0;
                    return openMenu(p, null) ? 1 : 0;
                })
                .then(Commands.argument("tab", StringArgument.word())
                    .suggests(TAB_SUGGESTIONS)
                    .executes(ctx -> {
                        ServerPlayer p = ctx.getSource().getPlayer();
                        if (p == null) return 0;
                        return openMenu(p, StringArgument.getString(ctx, "tab")) ? 1 : 0;
                    })))
            .then(Commands.literal("list")
                .executes(ctx -> {
                    ServerPlayer p = ctx.getSource().getPlayer();
                    if (p == null) return 0;
                    return listRecipes(p, null, 1) ? 1 : 0;
                })
                .then(Commands.argument("tab", StringArgument.word())
                    .suggests(TAB_SUGGESTIONS)
                    .executes(ctx -> {
                        ServerPlayer p = ctx.getSource().getPlayer();
                        if (p == null) return 0;
                        return listRecipes(p, StringArgument.getString(ctx, "tab"), 1) ? 1 : 0;
                    })
                    .then(Commands.argument("page", IntegerArgument.integer(1))
                        .executes(ctx -> {
                            ServerPlayer p = ctx.getSource().getPlayer();
                            if (p == null) return 0;
                            return listRecipes(p, StringArgument.getString(ctx, "tab"),
                                IntegerArgument.getInteger(ctx, "page")) ? 1 : 0;
                        }))))
            .then(Commands.literal("craft")
                .then(Commands.argument("recipe", StringArgument.word())
                    .suggests(RECIPE_SUGGESTIONS)
                    .executes(ctx -> {
                        ServerPlayer p = ctx.getSource().getPlayer();
                        if (p == null) return 0;
                        return craft(p, StringArgument.getString(ctx, "recipe"), 1, false) == Outcome.CRAFTED ? 1 : 0;
                    })
                    .then(Commands.argument("count", IntegerArgument.integer(1, MAX_CRAFT_COUNT))
                        .executes(ctx -> {
                            ServerPlayer p = ctx.getSource().getPlayer();
                            if (p == null) return 0;
                            return craft(p, StringArgument.getString(ctx, "recipe"),
                                IntegerArgument.getInteger(ctx, "count"), false) == Outcome.CRAFTED ? 1 : 0;
                        }))))
            .then(Commands.literal("status")
                .executes(ctx -> {
                    ServerPlayer p = ctx.getSource().getPlayer();
                    if (p == null) return 0;
                    return showStatus(p) ? 1 : 0;
                }))
            .then(Commands.literal("shortcut")
                .executes(ctx -> {
                    ServerPlayer p = ctx.getSource().getPlayer();
                    if (p == null) return 0;
                    return showPreferenceStatus(p, true) ? 1 : 0;
                })
                .then(Commands.literal("on").executes(ctx -> {
                    ServerPlayer p = ctx.getSource().getPlayer();
                    if (p == null) return 0;
                    return setPreference(p, true, true, true) ? 1 : 0;
                }))
                .then(Commands.literal("off").executes(ctx -> {
                    ServerPlayer p = ctx.getSource().getPlayer();
                    if (p == null) return 0;
                    return setPreference(p, true, false, true) ? 1 : 0;
                }))
                .then(Commands.literal("status").executes(ctx -> {
                    ServerPlayer p = ctx.getSource().getPlayer();
                    if (p == null) return 0;
                    return showPreferenceStatus(p, true) ? 1 : 0;
                })))
            .then(Commands.literal("feedback")
                .executes(ctx -> {
                    ServerPlayer p = ctx.getSource().getPlayer();
                    if (p == null) return 0;
                    return showPreferenceStatus(p, false) ? 1 : 0;
                })
                .then(Commands.literal("on").executes(ctx -> {
                    ServerPlayer p = ctx.getSource().getPlayer();
                    if (p == null) return 0;
                    return setPreference(p, false, true, true) ? 1 : 0;
                }))
                .then(Commands.literal("off").executes(ctx -> {
                    ServerPlayer p = ctx.getSource().getPlayer();
                    if (p == null) return 0;
                    return setPreference(p, false, false, true) ? 1 : 0;
                }))
                .then(Commands.literal("status").executes(ctx -> {
                    ServerPlayer p = ctx.getSource().getPlayer();
                    if (p == null) return 0;
                    return showPreferenceStatus(p, false) ? 1 : 0;
                })))
            .then(Commands.literal("toggle")
                .then(Commands.literal("shortcut").executes(ctx -> {
                    ServerPlayer p = ctx.getSource().getPlayer();
                    if (p == null) return 0;
                    return togglePreference(p, true, true) ? 1 : 0;
                }))
                .then(Commands.literal("feedback").executes(ctx -> {
                    ServerPlayer p = ctx.getSource().getPlayer();
                    if (p == null) return 0;
                    return togglePreference(p, false, true) ? 1 : 0;
                })));

        dispatcher.register(root);
    }
}
