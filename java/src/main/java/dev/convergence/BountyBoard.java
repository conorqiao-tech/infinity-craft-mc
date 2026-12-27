package dev.convergence;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gamerules.GameRules;

/**
 * Server-side personal Hunting, Mining, and Harvesting Bounty Board with a guarded 27-slot vanilla
 * chest menu, Bedrock/iPad command fallbacks, strict Survival/Hardcore mode isolation, anti-exploit
 * tracking (no Silk Touch ore farming, no immature crop farming, no friendly/agent kills), and
 * atomic Emerald + XP reward claiming.
 */
final class BountyBoard {
    static final String STATE_KEY = "bounty_board_v1";
    static final int FORMAT_VERSION = 1;
    static final long REROLL_COOLDOWN_TICKS = 6000L;
    static final int MENU_SIZE = 27;
    static final int MAIN_SLOTS = 36;
    static final int MAX_OVERLAY_CODE_POINTS = 120;

    static final int GUIDE_SLOT = 4;
    static final int SLAYER_SLOT = 11;
    static final int MINER_SLOT = 13;
    static final int HARVESTER_SLOT = 15;
    static final int REROLL_SLOT = 20;
    static final int SUMMARY_SLOT = 22;
    static final int CLOSE_SLOT = 24;

    private static final String FRIEND_TAG = "convergence_friend";

    private static final Set<EntityType<?>> TRACKED_MOBS = Set.of(
        EntityTypes.ZOMBIE,
        EntityTypes.SKELETON,
        EntityTypes.SPIDER,
        EntityTypes.CREEPER,
        EntityTypes.ENDERMAN
    );

    private static final Set<Block> TRACKED_ORES = Set.of(
        Blocks.COAL_ORE, Blocks.DEEPSLATE_COAL_ORE,
        Blocks.IRON_ORE, Blocks.DEEPSLATE_IRON_ORE,
        Blocks.COPPER_ORE, Blocks.DEEPSLATE_COPPER_ORE,
        Blocks.GOLD_ORE, Blocks.DEEPSLATE_GOLD_ORE,
        Blocks.REDSTONE_ORE, Blocks.DEEPSLATE_REDSTONE_ORE,
        Blocks.LAPIS_ORE, Blocks.DEEPSLATE_LAPIS_ORE
    );

    private static final Set<Block> TRACKED_CROPS = Set.of(
        Blocks.WHEAT,
        Blocks.CARROTS,
        Blocks.POTATOES
    );

    private BountyBoard() {}

    enum Category {
        SLAYER("slayer", "Slayer", "Slay", SLAYER_SLOT, Items.IRON_SWORD),
        MINER("miner", "Miner", "Mine", MINER_SLOT, Items.IRON_PICKAXE),
        HARVESTER("harvester", "Harvester", "Harvest", HARVESTER_SLOT, Items.GOLDEN_HOE);

        final String key;
        final String title;
        final String verb;
        final int slot;
        final Item icon;

        Category(String key, String title, String verb, int slot, Item icon) {
            this.key = key;
            this.title = title;
            this.verb = verb;
            this.slot = slot;
            this.icon = icon;
        }

        static Category atSlot(int slot) {
            for (Category c : values()) if (c.slot == slot) return c;
            return null;
        }
    }

    enum ContractDef {
        // Slayer pool (target 4..8, reward 4..6 emeralds + 40..60 XP)
        ZOMBIE(Category.SLAYER, "zombie", "Zombies", 6, 4, 40, EntityTypes.ZOMBIE, Set.of()),
        SKELETON(Category.SLAYER, "skeleton", "Skeletons", 6, 5, 45, EntityTypes.SKELETON, Set.of()),
        SPIDER(Category.SLAYER, "spider", "Spiders", 6, 4, 40, EntityTypes.SPIDER, Set.of()),
        CREEPER(Category.SLAYER, "creeper", "Creepers", 5, 5, 50, EntityTypes.CREEPER, Set.of()),
        ENDERMAN(Category.SLAYER, "enderman", "Endermen", 4, 6, 60, EntityTypes.ENDERMAN, Set.of()),

        // Miner pool (target 6..12, reward 3..5 emeralds + 35..55 XP)
        COAL_ORE(Category.MINER, "coal_ore", "Coal Ore", 12, 3, 35, null, Set.of(Blocks.COAL_ORE, Blocks.DEEPSLATE_COAL_ORE)),
        IRON_ORE(Category.MINER, "iron_ore", "Iron Ore", 10, 4, 45, null, Set.of(Blocks.IRON_ORE, Blocks.DEEPSLATE_IRON_ORE)),
        COPPER_ORE(Category.MINER, "copper_ore", "Copper Ore", 12, 3, 35, null, Set.of(Blocks.COPPER_ORE, Blocks.DEEPSLATE_COPPER_ORE)),
        GOLD_ORE(Category.MINER, "gold_ore", "Gold Ore", 8, 5, 50, null, Set.of(Blocks.GOLD_ORE, Blocks.DEEPSLATE_GOLD_ORE)),
        REDSTONE_ORE(Category.MINER, "redstone_ore", "Redstone Ore", 8, 4, 45, null, Set.of(Blocks.REDSTONE_ORE, Blocks.DEEPSLATE_REDSTONE_ORE)),
        LAPIS_ORE(Category.MINER, "lapis_ore", "Lapis Ore", 6, 5, 55, null, Set.of(Blocks.LAPIS_ORE, Blocks.DEEPSLATE_LAPIS_ORE)),

        // Harvester pool (target 8..16, reward 3..5 emeralds + 35..50 XP)
        WHEAT(Category.HARVESTER, "wheat", "Mature Wheat", 12, 3, 35, null, Set.of(Blocks.WHEAT)),
        CARROTS(Category.HARVESTER, "carrots", "Mature Carrots", 10, 4, 40, null, Set.of(Blocks.CARROTS)),
        POTATOES(Category.HARVESTER, "potatoes", "Mature Potatoes", 14, 5, 50, null, Set.of(Blocks.POTATOES));

        final Category category;
        final String id;
        final String label;
        final int target;
        final int emeralds;
        final int xp;
        final EntityType<?> entityType;
        final Set<Block> blocks;

        ContractDef(Category category, String id, String label, int target, int emeralds, int xp,
                    EntityType<?> entityType, Set<Block> blocks) {
            this.category = category;
            this.id = id;
            this.label = label;
            this.target = target;
            this.emeralds = emeralds;
            this.xp = xp;
            this.entityType = entityType;
            this.blocks = blocks;
        }

        boolean matchesEntity(LivingEntity entity) {
            return entityType != null && entity.getType() == entityType;
        }

        boolean matchesBlock(BlockState state) {
            return !blocks.isEmpty() && blocks.contains(state.getBlock());
        }

        static List<ContractDef> pool(Category category) {
            List<ContractDef> list = new ArrayList<>();
            for (ContractDef def : values()) if (def.category == category) list.add(def);
            return list;
        }

        static ContractDef byId(Category category, String id) {
            if (id == null || id.isEmpty()) return null;
            for (ContractDef def : values()) {
                if (def.category == category && def.id.equals(id)) return def;
            }
            return null;
        }
    }

    record Contract(ContractDef def, int progress, int target, int emeralds, int xp) {
        boolean isComplete() { return progress >= target; }

        Contract withProgress(int next) {
            return new Contract(def, Math.max(0, Math.min(target, next)), target, emeralds, xp);
        }

        CompoundTag save() {
            CompoundTag tag = new CompoundTag();
            tag.putString("id", def.id);
            tag.putInt("progress", progress);
            tag.putInt("target", target);
            tag.putInt("emeralds", emeralds);
            tag.putInt("xp", xp);
            return tag;
        }
    }

    static final class Board {
        final EnumMap<Category, Contract> contracts = new EnumMap<>(Category.class);
        int completed;
        int rollSeq;
        boolean hasLastReroll;
        long lastRerollTick;

        Contract get(Category cat) { return contracts.get(cat); }
        void set(Category cat, Contract contract) { contracts.put(cat, contract); }

        int readyCount() {
            int count = 0;
            for (Category c : Category.values()) {
                Contract slot = contracts.get(c);
                if (slot != null && slot.isComplete()) count++;
            }
            return count;
        }

        CompoundTag save() {
            CompoundTag tag = new CompoundTag();
            tag.putInt("completed", completed);
            tag.putInt("roll_seq", rollSeq);
            if (hasLastReroll) tag.putLong("last_reroll_tick", lastRerollTick);
            for (Category c : Category.values()) {
                Contract slot = contracts.get(c);
                if (slot != null) tag.put(c.key, slot.save());
            }
            return tag;
        }
    }

    enum ClaimOutcome {
        CLAIMED(""),
        REFUSED("Bounty Board is only available in Survival and Hardcore mode."),
        UNSUPPORTED_FORMAT("Saved bounty board data uses a newer format and was preserved untouched."),
        NOT_COMPLETE("That bounty is not complete yet."),
        OVERSIZED("Split oversized Emerald stacks before claiming. Contract kept."),
        NO_ROOM("Make room in your inventory for Emeralds before claiming. Contract kept.");

        final String message;

        ClaimOutcome(String message) { this.message = message; }
    }

    enum RerollOutcome {
        REROLLED("Rerolled incomplete bounties."),
        ALL_COMPLETE("All 3 contracts are complete — claim them before rerolling."),
        REFUSED("Bounty Board is only available in Survival and Hardcore mode."),
        UNSUPPORTED_FORMAT("Saved bounty board data uses a newer format and was preserved untouched."),
        COOLDOWN("Reroll is cooling down.");

        final String message;

        RerollOutcome(String message) { this.message = message; }
    }

    static void register() {
        ServerLivingEntityEvents.AFTER_DEATH.register(BountyBoard::onEntityDeath);
        PlayerBlockBreakEvents.AFTER.register((world, player, pos, state, blockEntity) -> {
            if (player instanceof ServerPlayer p && world instanceof ServerLevel level) {
                onBlockBreak(p, level, pos, state);
            }
        });
        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> dispatcher.register(
            Commands.literal("bounty")
                .executes(ctx -> open(ctx.getSource().getPlayerOrException()))
                .then(Commands.literal("status").executes(ctx -> statusCommand(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("claim").executes(ctx -> claimCommand(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("reroll").executes(ctx -> rerollCommand(ctx.getSource().getPlayerOrException())))
        ));
    }

    // ---- Security & eligibility gates -----------------------------------------------------------

    static boolean activePlayer(ServerPlayer p) {
        return p != null && !p.isRemoved() && !p.hasDisconnected() && p.connection != null
            && p.level().getServer().getPlayerList().getPlayer(p.getUUID()) == p;
    }

    static boolean eligibleMode(GameModes.Mode mode) {
        return mode == GameModes.Mode.SURVIVAL || mode == GameModes.Mode.HARDCORE;
    }

    static GameModes.Mode safeMode(ServerPlayer p) {
        try {
            return GameModes.current(p);
        } catch (IllegalStateException ignored) {
            return null;
        }
    }

    /** Active, alive, non-spectator, non-Creative, non-Adventure player in Survival or Hardcore matching their world. */
    static boolean usable(ServerPlayer p) {
        if (!activePlayer(p) || !ServerMenu.allowed(p)) return false;
        if (p.isCreative() || p.gameMode.getGameModeForPlayer() != GameType.SURVIVAL) return false;
        GameModes.Mode mode = safeMode(p);
        return eligibleMode(mode) && QoLPolishPack.modeMatchesLevel(mode, p.level());
    }

    static boolean editable(ServerPlayer p, ServerLevel level, BlockPos pos) {
        return p.level() == level
            && level.isInWorldBounds(pos)
            && level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) != null
            && level.getWorldBorder().isWithinBounds(pos)
            && level.mayInteract(p, pos);
    }

    static String modeKey(GameModes.Mode mode) {
        return switch (mode) {
            case SURVIVAL -> "survival";
            case HARDCORE -> "hardcore";
            default -> throw new IllegalArgumentException("Unsupported bounty mode: " + mode);
        };
    }

    static long currentTick(ServerPlayer p) {
        return p.level().getLevelData().getGameTime();
    }

    // ---- Text sanitization & overlay cap --------------------------------------------------------

    static String sanitizeText(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        StringBuilder out = new StringBuilder(raw.length());
        boolean lastSpace = false;
        for (int i = 0; i < raw.length(); ) {
            int cp = raw.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == '\u00A7') {
                if (i < raw.length()) i += Character.charCount(raw.codePointAt(i));
                continue;
            }
            if (Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT) continue;
            if (Character.isWhitespace(cp)) {
                if (!lastSpace && out.length() > 0) {
                    out.append(' ');
                    lastSpace = true;
                }
                continue;
            }
            out.appendCodePoint(cp);
            lastSpace = false;
        }
        int len = out.length();
        if (len > 0 && out.charAt(len - 1) == ' ') out.setLength(len - 1);
        return out.toString();
    }

    static String truncateCodePoints(String text, int maxCodePoints) {
        if (text == null || maxCodePoints <= 0) return "";
        if (text.codePointCount(0, text.length()) <= maxCodePoints) return text;
        if (maxCodePoints == 1) return text.substring(0, text.offsetByCodePoints(0, 1));
        return text.substring(0, text.offsetByCodePoints(0, maxCodePoints - 1)) + "\u2026";
    }

    static String formatOverlay(String text) {
        return truncateCodePoints(sanitizeText(text), MAX_OVERLAY_CODE_POINTS);
    }

    static void overlay(ServerPlayer p, String text) {
        QuickHudPanel.yieldHud(p);
        p.sendOverlayMessage(Component.literal(formatOverlay(text)));
    }

    // ---- Forward-compatible per-player NBT persistence ------------------------------------------

    static CompoundTag rawState(ServerPlayer p) {
        return GameModes.state(p).getCompoundOrEmpty(STATE_KEY);
    }

    /** Preserve unknown or future-format saved data untouched (fail closed). */
    static boolean writable(ServerPlayer p) {
        CompoundTag root = GameModes.state(p);
        if (!root.contains(STATE_KEY)) return true;
        CompoundTag saved = root.getCompound(STATE_KEY).orElse(null);
        if (saved == null) return false;
        if (!(saved.get("format") instanceof IntTag) || saved.getIntOr("format", -1) != FORMAT_VERSION) {
            return false;
        }
        for (String key : List.of("survival", "hardcore")) {
            if (!saved.contains(key)) continue;
            CompoundTag board = saved.getCompound(key).orElse(null);
            if (board == null) return false;
            if (board.contains("completed")
                && (!(board.get("completed") instanceof IntTag completedTag) || completedTag.value() < 0)) {
                return false;
            }
            if (board.contains("roll_seq")
                && (!(board.get("roll_seq") instanceof IntTag seqTag) || seqTag.value() < 0)) {
                return false;
            }
            if (board.contains("last_reroll_tick") && !(board.get("last_reroll_tick") instanceof LongTag)) return false;
            for (Category cat : Category.values()) {
                if (!board.contains(cat.key)) continue;
                CompoundTag slot = board.getCompound(cat.key).orElse(null);
                if (slot == null) return false;
                if (!(slot.get("id") instanceof StringTag idTag)) return false;
                ContractDef def = ContractDef.byId(cat, idTag.value());
                if (def == null) return false;
                if (!(slot.get("progress") instanceof IntTag progTag)
                    || progTag.value() < 0 || progTag.value() > def.target) return false;
                if (!(slot.get("target") instanceof IntTag targetTag) || targetTag.value() != def.target) return false;
                if (!(slot.get("emeralds") instanceof IntTag emeraldsTag) || emeraldsTag.value() != def.emeralds) return false;
                if (!(slot.get("xp") instanceof IntTag xpTag) || xpTag.value() != def.xp) return false;
            }
        }
        return true;
    }

    private static long mixSeed(UUID uuid, GameModes.Mode mode, Category category, int rollSeq) {
        long z = uuid.getMostSignificantBits() ^ Long.rotateLeft(uuid.getLeastSignificantBits(), 17)
            ^ ((long) (mode.ordinal() + 1) * 0x9E3779B97F4A7C15L)
            ^ ((long) (category.ordinal() + 1) * 0xBF58476D1CE4E5B9L)
            ^ ((long) rollSeq * 0x94D049BB133111EBL);
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    static Contract rollContract(UUID playerId, GameModes.Mode mode, Category category, int rollSeq, String avoidId) {
        List<ContractDef> pool = ContractDef.pool(category);
        List<ContractDef> candidates = new ArrayList<>(pool.size());
        for (ContractDef def : pool) {
            if (avoidId == null || !def.id.equals(avoidId)) candidates.add(def);
        }
        if (candidates.isEmpty()) candidates = pool;
        Random random = new Random(mixSeed(playerId, mode, category, rollSeq));
        ContractDef picked = candidates.get(random.nextInt(candidates.size()));
        return new Contract(picked, 0, picked.target, picked.emeralds, picked.xp);
    }

    /** Load the player's board for a mode without mutating NBT; returns null if unreadable/unsupported. */
    static Board readBoard(ServerPlayer p, GameModes.Mode mode) {
        if (!eligibleMode(mode) || !writable(p)) return null;
        CompoundTag saved = rawState(p);
        String key = modeKey(mode);
        CompoundTag tag = saved.contains(key) ? saved.getCompoundOrEmpty(key) : null;
        Board board = new Board();
        if (tag != null) {
            board.completed = Math.max(0, tag.getIntOr("completed", 0));
            board.rollSeq = Math.max(0, tag.getIntOr("roll_seq", 0));
            if (tag.contains("last_reroll_tick")) {
                board.hasLastReroll = true;
                board.lastRerollTick = tag.getLongOr("last_reroll_tick", 0L);
            }
        }
        for (Category cat : Category.values()) {
            Contract loaded = null;
            if (tag != null && tag.contains(cat.key)) {
                CompoundTag slot = tag.getCompoundOrEmpty(cat.key);
                ContractDef def = ContractDef.byId(cat, slot.getStringOr("id", ""));
                if (def != null) {
                    int target = Math.max(1, slot.getIntOr("target", def.target));
                    int progress = Math.max(0, Math.min(target, slot.getIntOr("progress", 0)));
                    int emeralds = Math.max(1, Math.min(64, slot.getIntOr("emeralds", def.emeralds)));
                    int xp = Math.max(1, Math.min(1000, slot.getIntOr("xp", def.xp)));
                    loaded = new Contract(def, progress, target, emeralds, xp);
                }
            }
            if (loaded == null) {
                loaded = rollContract(p.getUUID(), mode, cat, board.rollSeq, null);
            }
            board.set(cat, loaded);
        }
        return board;
    }

    /** Ensure a board exists on disk for the mode and return it. */
    static Board ensureBoard(ServerPlayer p, GameModes.Mode mode) {
        if (!eligibleMode(mode) || !writable(p)) return null;
        Board board = readBoard(p, mode);
        if (board == null) return null;
        CompoundTag saved = rawState(p);
        String key = modeKey(mode);
        if (!saved.contains(key)) {
            saveBoard(p, mode, board);
        }
        return board;
    }

    private static boolean writeBoardToState(ServerPlayer p, GameModes.Mode mode, Board board) {
        if (!eligibleMode(mode) || !writable(p)) return false;
        CompoundTag next = rawState(p).copy();
        next.putInt("format", FORMAT_VERSION);
        next.put(modeKey(mode), board.save());
        GameModes.state(p).put(STATE_KEY, next);
        return true;
    }

    static boolean saveBoard(ServerPlayer p, GameModes.Mode mode, Board board) {
        if (!writeBoardToState(p, mode, board)) return false;
        PlayerPersistence.save(p);
        return true;
    }

    // ---- Anti-exploit progression hooks ---------------------------------------------------------

    static boolean hasSilkTouch(ServerLevel level, ItemStack stack) {
        if (stack.isEmpty()) return false;
        var enchantments = stack.get(DataComponents.ENCHANTMENTS);
        if (enchantments == null || enchantments.isEmpty()) return false;
        var silkHolder = level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT).get(Enchantments.SILK_TOUCH);
        if (silkHolder.isPresent() && EnchantmentHelper.getItemEnchantmentLevel(silkHolder.get(), stack) > 0) {
            return true;
        }
        for (var entry : enchantments.entrySet()) {
            if (entry.getIntValue() > 0 && entry.getKey().is(Enchantments.SILK_TOUCH)) return true;
        }
        return false;
    }

    static void onEntityDeath(LivingEntity entity, DamageSource source) {
        if (entity == null || entity instanceof Player || source == null) return;
        if (!TRACKED_MOBS.contains(entity.getType())) return;
        if (entity.entityTags().contains(FRIEND_TAG) || entity.entityTags().contains(AgentCompanions.TAG)) return;
        if (!(source.getEntity() instanceof ServerPlayer killer)) return;
        if (killer.level() != entity.level() || !usable(killer) || !writable(killer)) return;
        ServerLevel level = killer.level();
        BlockPos pos = entity.blockPosition();
        if (!level.isInWorldBounds(pos)
            || level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == null
            || !level.getWorldBorder().isWithinBounds(pos)) return;

        GameModes.Mode mode = safeMode(killer);
        if (!eligibleMode(mode)) return;
        Board board = readBoard(killer, mode);
        if (board == null) return;
        Contract contract = board.get(Category.SLAYER);
        if (contract == null || contract.isComplete() || !contract.def.matchesEntity(entity)) return;

        Contract updated = contract.withProgress(contract.progress + 1);
        board.set(Category.SLAYER, updated);
        saveBoard(killer, mode, board);
        notifyProgress(killer, updated);
    }

    static void onBlockBreak(ServerPlayer p, ServerLevel level, BlockPos pos, BlockState state) {
        if (state == null) return;
        Block block = state.getBlock();
        boolean oreCandidate = TRACKED_ORES.contains(block);
        boolean cropCandidate = TRACKED_CROPS.contains(block);
        if (!oreCandidate && !cropCandidate) return;
        if (!usable(p) || !editable(p, level, pos) || !writable(p)) return;
        if (!Boolean.TRUE.equals(level.getGameRules().get(GameRules.BLOCK_DROPS))) return;

        GameModes.Mode mode = safeMode(p);
        if (!eligibleMode(mode)) return;
        Board board = readBoard(p, mode);
        if (board == null) return;

        if (oreCandidate) {
            Contract contract = board.get(Category.MINER);
            if (contract == null || contract.isComplete() || !contract.def.matchesBlock(state)) return;
            ItemStack held = p.getMainHandItem();
            if (held.isEmpty() || !held.isCorrectToolForDrops(state) || hasSilkTouch(level, held)) return;
            Contract updated = contract.withProgress(contract.progress + 1);
            board.set(Category.MINER, updated);
            saveBoard(p, mode, board);
            notifyProgress(p, updated);
            return;
        }

        if (cropCandidate && block instanceof CropBlock crop && crop.isMaxAge(state)) {
            Contract contract = board.get(Category.HARVESTER);
            if (contract == null || contract.isComplete() || !contract.def.matchesBlock(state)) return;
            Contract updated = contract.withProgress(contract.progress + 1);
            board.set(Category.HARVESTER, updated);
            saveBoard(p, mode, board);
            notifyProgress(p, updated);
        }
    }

    private static void notifyProgress(ServerPlayer p, Contract contract) {
        if (contract.isComplete()) {
            overlay(p, "Bounty ready: " + contract.def.category.verb + " " + contract.progress + "/" + contract.target
                + " " + contract.def.label + "! Use /bounty claim.");
        } else {
            overlay(p, "Bounty: " + contract.def.category.verb + " " + contract.progress + "/" + contract.target
                + " " + contract.def.label);
        }
    }

    // ---- Atomic reward claiming & rerolling -----------------------------------------------------

    private static boolean hasOversizedEmerald(List<ItemStack> slots) {
        for (ItemStack stack : slots) {
            if (stack.is(Items.EMERALD) && (stack.getCount() < 1 || stack.getCount() > stack.getMaxStackSize())) {
                return true;
            }
        }
        return false;
    }

    private static boolean give(List<ItemStack> slots, ItemStack reward) {
        ItemStack left = reward.copy();
        for (ItemStack stack : slots) {
            if (left.isEmpty()) return true;
            if (stack.isEmpty() || !ItemStack.isSameItemSameComponents(stack, left)) continue;
            int space = stack.getMaxStackSize() - stack.getCount();
            int moved = Math.min(left.getCount(), space);
            if (moved <= 0) continue;
            stack.grow(moved);
            left.shrink(moved);
        }
        for (int i = 0; i < slots.size() && !left.isEmpty(); i++) {
            if (!slots.get(i).isEmpty()) continue;
            int moved = Math.min(left.getCount(), left.getMaxStackSize());
            slots.set(i, left.copyWithCount(moved));
            left.shrink(moved);
        }
        return left.isEmpty();
    }

    static ClaimOutcome claimContract(ServerPlayer p, Category category) {
        if (!usable(p)) return ClaimOutcome.REFUSED;
        if (!writable(p)) return ClaimOutcome.UNSUPPORTED_FORMAT;
        GameModes.Mode mode = safeMode(p);
        if (!eligibleMode(mode)) return ClaimOutcome.REFUSED;
        Board board = ensureBoard(p, mode);
        if (board == null) return ClaimOutcome.UNSUPPORTED_FORMAT;
        Contract contract = board.get(category);
        if (contract == null || !contract.isComplete()) return ClaimOutcome.NOT_COMPLETE;

        Inventory inventory = p.getInventory();
        List<ItemStack> slots = new ArrayList<>(MAIN_SLOTS);
        for (int i = 0; i < MAIN_SLOTS; i++) slots.add(inventory.getItem(i).copy());
        if (hasOversizedEmerald(slots)) return ClaimOutcome.OVERSIZED;

        ItemStack reward = new ItemStack(Items.EMERALD, contract.emeralds);
        if (!give(slots, reward)) return ClaimOutcome.NO_ROOM;

        // Stage contract replacement, inventory reward, and XP together, then persist ONE coherent snapshot.
        board.rollSeq = board.rollSeq == Integer.MAX_VALUE ? 1 : board.rollSeq + 1;
        Contract next = rollContract(p.getUUID(), mode, category, board.rollSeq, contract.def.id);
        board.set(category, next);
        if (board.completed < Integer.MAX_VALUE) board.completed++;
        if (!writeBoardToState(p, mode, board)) return ClaimOutcome.UNSUPPORTED_FORMAT;

        for (int i = 0; i < MAIN_SLOTS; i++) {
            if (!ItemStack.matches(inventory.getItem(i), slots.get(i))) {
                inventory.setItem(i, slots.get(i));
            }
        }
        inventory.setChanged();
        p.containerMenu.broadcastChanges();
        p.giveExperiencePoints(contract.xp);
        PlayerPersistence.save(p);

        ServerLevel level = p.level();
        level.playSound(null, p.getX(), p.getY(), p.getZ(),
            SoundEvents.UI_TOAST_CHALLENGE_COMPLETE, SoundSource.PLAYERS, 0.85F, 1.0F);
        level.sendParticles(ParticleTypes.HAPPY_VILLAGER,
            p.getX(), p.getY() + 1.0, p.getZ(), 12, 0.45, 0.5, 0.45, 0.05);
        overlay(p, "Claimed " + contract.def.category.title + " bounty: +" + contract.emeralds
            + " Emeralds, +" + contract.xp + " XP (Total: " + board.completed + ")");
        return ClaimOutcome.CLAIMED;
    }

    static long remainingRerollTicks(Board board, long now) {
        if (board == null || !board.hasLastReroll) return 0L;
        long elapsed = now - board.lastRerollTick;
        if (elapsed < 0L || elapsed >= REROLL_COOLDOWN_TICKS) return 0L;
        return REROLL_COOLDOWN_TICKS - elapsed;
    }

    static String formatTicks(long ticks) {
        long totalSeconds = Math.max(1L, (ticks + 19L) / 20L);
        long minutes = totalSeconds / 60L;
        long seconds = totalSeconds % 60L;
        return minutes > 0 ? minutes + "m " + seconds + "s" : seconds + "s";
    }

    static RerollOutcome reroll(ServerPlayer p, long now) {
        if (!usable(p)) return RerollOutcome.REFUSED;
        if (!writable(p)) return RerollOutcome.UNSUPPORTED_FORMAT;
        GameModes.Mode mode = safeMode(p);
        if (!eligibleMode(mode)) return RerollOutcome.REFUSED;
        Board board = ensureBoard(p, mode);
        if (board == null) return RerollOutcome.UNSUPPORTED_FORMAT;
        int rerolled = 0;
        for (Category cat : Category.values()) {
            Contract prev = board.get(cat);
            if (prev == null || !prev.isComplete()) rerolled++;
        }
        if (rerolled == 0) return RerollOutcome.ALL_COMPLETE;
        if (remainingRerollTicks(board, now) > 0L) return RerollOutcome.COOLDOWN;

        board.rollSeq = board.rollSeq == Integer.MAX_VALUE ? 1 : board.rollSeq + 1;
        for (Category cat : Category.values()) {
            Contract prev = board.get(cat);
            if (prev != null && prev.isComplete()) continue;
            String prevId = prev != null ? prev.def.id : null;
            board.set(cat, rollContract(p.getUUID(), mode, cat, board.rollSeq, prevId));
        }
        board.hasLastReroll = true;
        board.lastRerollTick = now;
        saveBoard(p, mode, board);

        p.level().playSound(null, p.getX(), p.getY(), p.getZ(),
            SoundEvents.VILLAGER_WORK_CARTOGRAPHER, SoundSource.PLAYERS, 0.8F, 1.05F);
        overlay(p, "Bounty Board rerolled (" + mode.name() + "): " + rerolled
            + " fresh " + (rerolled == 1 ? "contract" : "contracts") + " ready!");
        return RerollOutcome.REROLLED;
    }

    // ---- Commands (/bounty, /bounty status, /bounty claim, /bounty reroll) ----------------------

    static int open(ServerPlayer p) {
        if (!activePlayer(p)) return 0;
        if (!usable(p)) {
            CommunityServer.say(p, ClaimOutcome.REFUSED.message);
            return 0;
        }
        if (!writable(p)) {
            CommunityServer.say(p, ClaimOutcome.UNSUPPORTED_FORMAT.message);
            return 0;
        }
        if (!InfinityJourney.emptyScreen(p)) {
            CommunityServer.say(p, "Close your current screen and empty your cursor before opening the Bounty Board.");
            return 0;
        }
        GameModes.Mode mode = safeMode(p);
        if (!eligibleMode(mode)) {
            CommunityServer.say(p, ClaimOutcome.REFUSED.message);
            return 0;
        }
        Board board = ensureBoard(p, mode);
        if (board == null) {
            CommunityServer.say(p, ClaimOutcome.UNSUPPORTED_FORMAT.message);
            return 0;
        }
        SimpleContainer chest = new SimpleContainer(MENU_SIZE);
        populateView(chest, mode, board, currentTick(p));
        p.openMenu(new SimpleMenuProvider(
            (sync, inventory, who) -> new Handler(sync, inventory, chest, p, mode),
            Component.literal("Bounty Board")
        ));
        return p.containerMenu instanceof Handler ? 1 : 0;
    }

    static int statusCommand(ServerPlayer p) {
        if (!activePlayer(p)) return 0;
        if (!usable(p)) {
            CommunityServer.say(p, ClaimOutcome.REFUSED.message);
            return 0;
        }
        if (!writable(p)) {
            CommunityServer.say(p, ClaimOutcome.UNSUPPORTED_FORMAT.message);
            return 0;
        }
        GameModes.Mode mode = safeMode(p);
        if (!eligibleMode(mode)) return 0;
        Board board = ensureBoard(p, mode);
        if (board == null) return 0;
        long remain = remainingRerollTicks(board, currentTick(p));
        StringBuilder sb = new StringBuilder();
        sb.append("Bounty Board [").append(mode.name()).append("] • Completed: ").append(board.completed);
        for (Category cat : Category.values()) {
            Contract c = board.get(cat);
            sb.append(" | ").append(cat.title).append(": ").append(c.def.label)
                .append(" ").append(c.progress).append("/").append(c.target)
                .append(c.isComplete() ? " [READY]" : "")
                .append(" (").append(c.emeralds).append("E+").append(c.xp).append("XP)");
        }
        boolean allComplete = board.readyCount() == Category.values().length;
        sb.append(" | Reroll: ").append(allComplete ? "Claim First" : (remain > 0L ? formatTicks(remain) : "Ready"));
        CommunityServer.say(p, sanitizeText(sb.toString()));
        overlay(p, "Bounties [" + mode.name() + "]: " + board.readyCount() + "/3 ready • Completed: " + board.completed);
        return 1;
    }

    static int claimCommand(ServerPlayer p) {
        if (!activePlayer(p)) return 0;
        if (!usable(p)) {
            CommunityServer.say(p, ClaimOutcome.REFUSED.message);
            return 0;
        }
        if (!writable(p)) {
            CommunityServer.say(p, ClaimOutcome.UNSUPPORTED_FORMAT.message);
            return 0;
        }
        if (!InfinityJourney.emptyScreen(p)) {
            CommunityServer.say(p, "Close your current screen and empty your cursor before claiming bounties.");
            return 0;
        }
        GameModes.Mode mode = safeMode(p);
        if (!eligibleMode(mode)) return 0;
        Board board = ensureBoard(p, mode);
        if (board == null) return 0;

        int claimed = 0;
        int totalEmeralds = 0;
        int totalXp = 0;
        ClaimOutcome blocking = null;
        for (Category cat : Category.values()) {
            Contract before = board.get(cat);
            if (before == null || !before.isComplete()) continue;
            ClaimOutcome outcome = claimContract(p, cat);
            if (outcome == ClaimOutcome.CLAIMED) {
                claimed++;
                totalEmeralds += before.emeralds;
                totalXp += before.xp;
                board = readBoard(p, mode);
                if (board == null) break;
            } else if (outcome == ClaimOutcome.NO_ROOM) {
                if (blocking == null) blocking = outcome;
            } else {
                blocking = outcome;
                break;
            }
        }
        if (claimed > 0) {
            String summary = "Claimed " + claimed + " " + (claimed == 1 ? "bounty" : "bounties")
                + ": +" + totalEmeralds + " Emeralds, +" + totalXp + " XP.";
            if (blocking != null) summary += " " + blocking.message;
            CommunityServer.say(p, sanitizeText(summary));
            overlay(p, "Claimed " + claimed + " • +" + totalEmeralds + " Emeralds +" + totalXp + " XP");
            return claimed;
        }
        if (blocking != null) {
            CommunityServer.say(p, blocking.message);
            overlay(p, blocking.message);
            return 0;
        }
        CommunityServer.say(p, "No completed bounties ready to claim. Use /bounty status to view progress.");
        overlay(p, "No completed bounties ready to claim.");
        return 0;
    }

    static int rerollCommand(ServerPlayer p) {
        if (!activePlayer(p)) return 0;
        if (!usable(p)) {
            CommunityServer.say(p, RerollOutcome.REFUSED.message);
            return 0;
        }
        if (!writable(p)) {
            CommunityServer.say(p, RerollOutcome.UNSUPPORTED_FORMAT.message);
            return 0;
        }
        if (!InfinityJourney.emptyScreen(p)) {
            CommunityServer.say(p, "Close your current screen and empty your cursor before rerolling bounties.");
            return 0;
        }
        long now = currentTick(p);
        RerollOutcome outcome = reroll(p, now);
        if (outcome == RerollOutcome.REROLLED) {
            CommunityServer.say(p, "Bounty Board rerolled! Use /bounty or /bounty status to inspect your new contracts.");
            return 1;
        }
        if (outcome == RerollOutcome.COOLDOWN) {
            GameModes.Mode mode = safeMode(p);
            Board board = mode != null ? readBoard(p, mode) : null;
            long remain = remainingRerollTicks(board, now);
            String msg = "Reroll cooling down — wait " + formatTicks(remain) + ".";
            CommunityServer.say(p, msg);
            overlay(p, msg);
            return 0;
        }
        CommunityServer.say(p, outcome.message);
        return 0;
    }

    // ---- Guarded 27-slot Chest Menu -------------------------------------------------------------

    private static void setIcon(SimpleContainer view, int slot, Item item, boolean glint, String name, String... lore) {
        ItemStack stack = new ItemStack(item);
        stack.set(DataComponents.CUSTOM_NAME, Component.literal(sanitizeText(name)));
        stack.set(DataComponents.LORE, new ItemLore(
            Arrays.stream(lore).map(BountyBoard::sanitizeText).map(Component::literal).map(c -> (Component) c).toList()));
        if (glint) stack.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true);
        view.setItem(slot, stack);
    }

    private static void populateView(SimpleContainer view, GameModes.Mode mode, Board board, long now) {
        for (int i = 0; i < view.getContainerSize(); i++) view.setItem(i, ItemStack.EMPTY);

        setIcon(view, GUIDE_SLOT, Items.BOOK, false,
            "Bounty Board (" + mode.name() + ")",
            "Click a completed contract to claim Emeralds and XP.",
            "Commands: /bounty status, /bounty claim, /bounty reroll.",
            "Survival and Hardcore progress are saved separately.");

        for (Category cat : Category.values()) {
            Contract c = board.get(cat);
            boolean ready = c.isComplete();
            String title = (ready ? "[READY] " : "") + cat.title + ": " + c.def.label;
            String progressLine = "Progress: " + c.progress + "/" + c.target + (ready ? " (Click to claim!)" : "");
            String rewardLine = "Reward: " + c.emeralds + " Emeralds + " + c.xp + " XP";
            String ruleLine = switch (cat) {
                case SLAYER -> "Kill natural hostile mobs (friends & agents excluded).";
                case MINER -> "Mine ore with proper pickaxe (no Silk Touch).";
                case HARVESTER -> "Break fully mature crops only.";
            };
            setIcon(view, cat.slot, cat.icon, ready, title, progressLine, rewardLine, ruleLine);
        }

        long remain = remainingRerollTicks(board, now);
        boolean allComplete = board.readyCount() == Category.values().length;
        setIcon(view, REROLL_SLOT, Items.CLOCK, remain == 0L && !allComplete,
            allComplete
                ? "Reroll Contracts (Claim First)"
                : (remain == 0L ? "Reroll Contracts (Ready)" : "Reroll Contracts (" + formatTicks(remain) + ")"),
            allComplete
                ? "Claim completed contracts before rerolling."
                : (remain == 0L ? "Click to reroll uncompleted contracts." : "Cooldown: " + formatTicks(remain) + " remaining."),
            "Completed contracts are kept; resets uncompleted progress (5m cooldown per mode).");

        setIcon(view, SUMMARY_SLOT, Items.EMERALD, board.completed > 0,
            "Completed Bounties: " + board.completed,
            "Mode: " + mode.name(),
            "Ready to claim: " + board.readyCount() + "/3");

        setIcon(view, CLOSE_SLOT, Items.BARRIER, false, "Close");
    }

    static final class Handler extends ChestMenu {
        final ServerPlayer owner;
        final ServerGamePacketListenerImpl connection;
        final ServerLevel world;
        final GameModes.Mode mode;
        final SimpleContainer chest;
        private boolean displayedRerollReady;
        String notice = "";

        Handler(int sync, Inventory inventory, SimpleContainer chest, ServerPlayer owner, GameModes.Mode mode) {
            super(MenuType.GENERIC_9x3, sync, inventory, chest, 3);
            this.owner = owner;
            this.connection = owner.connection;
            this.world = owner.level();
            this.mode = mode;
            this.chest = chest;
            Board initial = readBoard(owner, mode);
            long now = currentTick(owner);
            this.displayedRerollReady = initial != null
                && remainingRerollTicks(initial, now) == 0L
                && initial.readyCount() < Category.values().length;
        }

        private void refreshView() {
            Board board = readBoard(owner, mode);
            long now = currentTick(owner);
            if (board != null) {
                this.displayedRerollReady = remainingRerollTicks(board, now) == 0L
                    && board.readyCount() < Category.values().length;
                populateView(chest, mode, board, now);
            } else {
                this.displayedRerollReady = false;
            }
        }

        @Override public boolean stillValid(Player p) {
            return p == owner
                && owner.connection == connection
                && owner.containerMenu == this
                && usable(owner)
                && writable(owner)
                && owner.level() == world
                && safeMode(owner) == mode;
        }

        @Override public ItemStack quickMoveStack(Player p, int slot) {
            return ItemStack.EMPTY;
        }

        @Override public void setSelectedBundleItemIndex(int slot, int selected) {}

        @Override public void clicked(int slot, int button, ContainerInput action, Player p) {
            if (p != owner || owner.connection != connection || owner.containerMenu != this) return;
            if (!stillValid(p)) {
                owner.closeContainer();
                return;
            }
            if ((action != ContainerInput.PICKUP && action != ContainerInput.QUICK_MOVE)
                || button < 0 || button > 1
                || !getCarried().isEmpty()) {
                sendAllDataToRemote();
                return;
            }
            if (slot == CLOSE_SLOT) {
                owner.closeContainer();
                return;
            }
            if (slot == REROLL_SLOT) {
                long now = currentTick(owner);
                if (!displayedRerollReady) {
                    Board board = readBoard(owner, mode);
                    boolean readyNow = board != null
                        && remainingRerollTicks(board, now) == 0L
                        && board.readyCount() < Category.values().length;
                    if (readyNow) {
                        refreshView();
                        notice = "Reroll is now ready — click again to reroll.";
                        overlay(owner, notice);
                        sendAllDataToRemote();
                        return;
                    }
                }
                RerollOutcome outcome = reroll(owner, now);
                if (outcome == RerollOutcome.COOLDOWN) {
                    Board board = readBoard(owner, mode);
                    notice = "Reroll cooling down (" + formatTicks(remainingRerollTicks(board, now)) + ").";
                    overlay(owner, notice);
                } else {
                    notice = outcome.message;
                    if (outcome != RerollOutcome.REROLLED) overlay(owner, notice);
                }
                refreshView();
                sendAllDataToRemote();
                return;
            }
            Category cat = Category.atSlot(slot);
            if (cat != null) {
                Board board = readBoard(owner, mode);
                Contract current = board != null ? board.get(cat) : null;
                if (current != null && current.isComplete()) {
                    ClaimOutcome outcome = claimContract(owner, cat);
                    notice = outcome == ClaimOutcome.CLAIMED
                        ? "Claimed " + cat.title + " bounty."
                        : outcome.message;
                    if (outcome != ClaimOutcome.CLAIMED) overlay(owner, notice);
                } else if (current != null) {
                    notice = cat.title + ": " + current.def.label + " " + current.progress + "/" + current.target
                        + " (" + current.emeralds + " Emeralds + " + current.xp + " XP)";
                    overlay(owner, notice);
                }
                refreshView();
                sendAllDataToRemote();
                return;
            }
            sendAllDataToRemote();
        }
    }
}
