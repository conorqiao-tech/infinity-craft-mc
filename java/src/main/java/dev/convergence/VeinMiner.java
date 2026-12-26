package dev.convergence;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.Tool;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gamerules.GameRules;

/**
 * Sneak-VeinMiner for natural ore veins using ordinary vanilla pickaxes.
 * Companion to {@link VanillaPlusCraft}'s Sneak-Timber and {@link InfinityOreSurvey}.
 * Runs entirely on the server so Java and Bedrock (Geyser) players share identical behavior.
 */
final class VeinMiner {
    static final String STATE_KEY = "vein_miner_v1";
    static final int FORMAT_VERSION = 1;
    static final String TOGGLE_ENABLED = "enabled";
    static final int MAX_EXTRA_BLOCKS = 24;
    static final int MAX_RADIUS = 6;
    static final int MAX_OVERLAY_CODE_POINTS = 120;

    private static final int[][] NEIGHBORS_26 = buildNeighbors26();
    private static final Map<Block, OreFamily> BLOCK_FAMILIES = buildFamilies();
    private static boolean mining;

    private VeinMiner() {}

    enum OreFamily {
        COAL("Coal"),
        IRON("Iron"),
        COPPER("Copper"),
        GOLD("Gold"),
        REDSTONE("Redstone"),
        LAPIS("Lapis"),
        DIAMOND("Diamond"),
        EMERALD("Emerald"),
        NETHER_QUARTZ("Nether Quartz"),
        NETHER_GOLD("Nether Gold");

        final String label;

        OreFamily(String label) {
            this.label = label;
        }

        static OreFamily of(BlockState state) {
            return state == null ? null : BLOCK_FAMILIES.get(state.getBlock());
        }
    }

    private static int[][] buildNeighbors26() {
        List<int[]> offsets = new ArrayList<>(26);
        for (int dx = -1; dx <= 1; dx++) {
            for (int dy = -1; dy <= 1; dy++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (dx != 0 || dy != 0 || dz != 0) offsets.add(new int[]{dx, dy, dz});
                }
            }
        }
        return offsets.toArray(new int[0][]);
    }

    private static Map<Block, OreFamily> buildFamilies() {
        Map<Block, OreFamily> map = new HashMap<>();
        map.put(Blocks.COAL_ORE, OreFamily.COAL);
        map.put(Blocks.DEEPSLATE_COAL_ORE, OreFamily.COAL);
        map.put(Blocks.IRON_ORE, OreFamily.IRON);
        map.put(Blocks.DEEPSLATE_IRON_ORE, OreFamily.IRON);
        map.put(Blocks.COPPER_ORE, OreFamily.COPPER);
        map.put(Blocks.DEEPSLATE_COPPER_ORE, OreFamily.COPPER);
        map.put(Blocks.GOLD_ORE, OreFamily.GOLD);
        map.put(Blocks.DEEPSLATE_GOLD_ORE, OreFamily.GOLD);
        // Matches both lit and unlit RedStoneOreBlock states because LIT is a BlockState property.
        map.put(Blocks.REDSTONE_ORE, OreFamily.REDSTONE);
        map.put(Blocks.DEEPSLATE_REDSTONE_ORE, OreFamily.REDSTONE);
        map.put(Blocks.LAPIS_ORE, OreFamily.LAPIS);
        map.put(Blocks.DEEPSLATE_LAPIS_ORE, OreFamily.LAPIS);
        map.put(Blocks.DIAMOND_ORE, OreFamily.DIAMOND);
        map.put(Blocks.DEEPSLATE_DIAMOND_ORE, OreFamily.DIAMOND);
        map.put(Blocks.EMERALD_ORE, OreFamily.EMERALD);
        map.put(Blocks.DEEPSLATE_EMERALD_ORE, OreFamily.EMERALD);
        map.put(Blocks.NETHER_QUARTZ_ORE, OreFamily.NETHER_QUARTZ);
        map.put(Blocks.NETHER_GOLD_ORE, OreFamily.NETHER_GOLD);
        // Ancient Debris is intentionally excluded.
        return Map.copyOf(map);
    }

    static void register() {
        PlayerBlockBreakEvents.BEFORE.register((world, player, pos, state, blockEntity) -> {
            if (player instanceof ServerPlayer p && world instanceof ServerLevel level) {
                mineVein(p, level, pos, state);
            }
            return true;
        });
        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> dispatcher.register(
            Commands.literal("vein")
                .executes(ctx -> toggle(ctx.getSource().getPlayerOrException()))
                .then(Commands.literal("on").executes(ctx -> setEnabled(ctx.getSource().getPlayerOrException(), true)))
                .then(Commands.literal("off").executes(ctx -> setEnabled(ctx.getSource().getPlayerOrException(), false)))
                .then(Commands.literal("status").executes(ctx -> status(ctx.getSource().getPlayerOrException())))));
    }

    // ---- Identity, permission, and persistence gates ------------------------------------------

    static boolean isCurrentPlayer(ServerPlayer p) {
        return p != null && !p.isRemoved() && !p.hasDisconnected() && p.connection != null
            && p.level().getServer().getPlayerList().getPlayer(p.getUUID()) == p;
    }

    static boolean usable(ServerPlayer p) {
        if (!isCurrentPlayer(p) || !ServerMenu.allowed(p) || p.gameMode.getGameModeForPlayer() == GameType.ADVENTURE) {
            return false;
        }
        var mode = GameModes.current(p);
        return (mode == GameModes.Mode.SURVIVAL || mode == GameModes.Mode.HARDCORE || mode == GameModes.Mode.CREATIVE)
            && GameModes.of(p.level()) == mode;
    }

    private static boolean editable(ServerPlayer p, ServerLevel level, BlockPos pos) {
        return level.isInWorldBounds(pos)
            && level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) != null
            && level.getWorldBorder().isWithinBounds(pos)
            && level.mayInteract(p, pos)
            && p.mayInteract(level, pos);
    }

    static CompoundTag rawState(ServerPlayer p) {
        return GameModes.state(p).getCompoundOrEmpty(STATE_KEY);
    }

    /** Preserve unknown or future-format saved data rather than overwriting it. */
    static boolean writable(ServerPlayer p) {
        var root = GameModes.state(p);
        if (!root.contains(STATE_KEY)) return true;
        var saved = root.getCompound(STATE_KEY).orElse(null);
        if (saved == null || !(saved.get("format") instanceof IntTag) || saved.getIntOr("format", -1) != FORMAT_VERSION) {
            return false;
        }
        if (saved.contains(TOGGLE_ENABLED)) {
            if (!(saved.get(TOGGLE_ENABLED) instanceof ByteTag)) return false;
            byte value = saved.getByteOr(TOGGLE_ENABLED, (byte) -1);
            if (value != 0 && value != 1) return false;
        }
        return true;
    }

    static boolean enabled(ServerPlayer p) {
        if (!GameModes.state(p).contains(STATE_KEY)) return true;
        if (!writable(p)) return false;
        return rawState(p).getBooleanOr(TOGGLE_ENABLED, true);
    }

    static int toggle(ServerPlayer p) {
        if (!isCurrentPlayer(p)) return 0;
        if (!writable(p)) {
            CommunityServer.say(p, "Saved Vein Miner settings need host review; existing data was preserved.");
            return 0;
        }
        return setEnabled(p, !enabled(p));
    }

    static int setEnabled(ServerPlayer p, boolean value) {
        if (!isCurrentPlayer(p)) return 0;
        if (!writable(p)) {
            CommunityServer.say(p, "Saved Vein Miner settings need host review; existing data was preserved.");
            return 0;
        }
        var next = rawState(p).copy();
        next.putInt("format", FORMAT_VERSION);
        next.putBoolean(TOGGLE_ENABLED, value);
        GameModes.state(p).put(STATE_KEY, next);
        PlayerPersistence.save(p);
        CommunityServer.say(p, value
            ? "Vein Miner ON: sneak while mining an ore with a vanilla pickaxe to clear connected ores (up to 25). /vein off disables it."
            : "Vein Miner OFF: ores break one at a time. /vein on enables it again.");
        return 1;
    }

    static int status(ServerPlayer p) {
        if (!isCurrentPlayer(p)) return 0;
        String text = !writable(p)
            ? "Vein Miner • unavailable (saved data format needs host review and is preserved)."
            : "Vein Miner • " + (enabled(p) ? "ON" : "OFF") + " (sneak + vanilla pickaxe, up to 25 ores, radius 6). Use /vein on|off.";
        return CommunityServer.say(p, text);
    }

    static String sanitizeOverlay(String text) {
        if (text == null || text.isEmpty()) return "";
        StringBuilder out = new StringBuilder(Math.min(text.length(), MAX_OVERLAY_CODE_POINTS));
        int count = 0;
        for (int i = 0; i < text.length() && count < MAX_OVERLAY_CODE_POINTS; ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (cp >= 0x20 && cp != 0x7F && cp != '\u00A7') {
                out.appendCodePoint(cp);
                count++;
            }
        }
        return out.toString();
    }

    // ---- Tool checks --------------------------------------------------------------------------

    /** Only ordinary vanilla pickaxes without custom data or oversized stacks. */
    static boolean vanillaPickaxe(ItemStack stack) {
        return !stack.isEmpty()
            && stack.getCount() <= stack.getMaxStackSize()
            && stack.is(ItemTags.PICKAXES)
            && !Convergence.custom(stack)
            && !ServerMenu.isNavigator(stack)
            && stack.get(DataComponents.CUSTOM_DATA) == null
            && Convergence.id(stack).startsWith("minecraft:");
    }

    /**
     * PlayerBlockBreakEvents.BEFORE runs before vanilla wears the pickaxe for the origin ore, so
     * one break's wear is reserved for that pending break and one more is reserved for the next
     * extra block so Vein Miner never breaks the player's pickaxe.
     */
    static boolean pickaxeReady(ServerPlayer p) {
        var pick = p.getMainHandItem();
        if (!vanillaPickaxe(pick)) return false;
        if (p.hasInfiniteMaterials() || !pick.isDamageableItem()) return true;
        Tool tool = pick.get(DataComponents.TOOL);
        int perBreak = tool != null ? Math.max(0, tool.damagePerBlock()) : 1;
        return perBreak == 0 || pick.getDamageValue() + 2L * perBreak < pick.getMaxDamage();
    }

    static boolean ready(ServerPlayer p, ServerLevel level) {
        return !mining
            && p.level() == level
            && p.isShiftKeyDown()
            && usable(p)
            && enabled(p)
            && pickaxeReady(p)
            && (level.getGameRules().get(GameRules.BLOCK_DROPS) || p.isCreative());
    }

    // ---- 26-neighbor ore vein BFS -------------------------------------------------------------

    /**
     * Returns up to {@link #MAX_EXTRA_BLOCKS} extra connected ore blocks matching {@code family}
     * within Chebyshev radius {@link #MAX_RADIUS} of {@code origin}. Never loads unloaded chunks.
     */
    static List<BlockPos> vein(ServerPlayer p, ServerLevel level, BlockPos origin, OreFamily family, ItemStack pickaxe) {
        if (family == null || !vanillaPickaxe(pickaxe)) return List.of();
        var found = new ArrayList<BlockPos>(MAX_EXTRA_BLOCKS);
        var seen = new HashSet<BlockPos>();
        var queue = new ArrayDeque<BlockPos>();
        var start = origin.immutable();
        seen.add(start);
        queue.add(start);
        while (!queue.isEmpty() && found.size() < MAX_EXTRA_BLOCKS) {
            var at = queue.removeFirst();
            for (var delta : NEIGHBORS_26) {
                if (found.size() >= MAX_EXTRA_BLOCKS) break;
                var next = at.offset(delta[0], delta[1], delta[2]);
                if (Math.abs(next.getX() - start.getX()) > MAX_RADIUS
                    || Math.abs(next.getY() - start.getY()) > MAX_RADIUS
                    || Math.abs(next.getZ() - start.getZ()) > MAX_RADIUS) {
                    continue;
                }
                if (!seen.add(next) || !editable(p, level, next)) continue;
                var state = level.getBlockState(next);
                if (OreFamily.of(state) != family || !pickaxe.isCorrectToolForDrops(state)) continue;
                found.add(next);
                queue.add(next);
            }
        }
        return found;
    }

    /**
     * Breaks connected same-family ores before vanilla breaks {@code origin}, routing each extra
     * break through {@link net.minecraft.server.level.ServerPlayerGameMode#destroyBlock} so drops,
     * Fortune, Silk Touch, Unbreaking, XP, {@code Stats.BLOCK_MINED}, exhaustion, and
     * {@link InfinityOreSurvey} all stay vanilla.
     */
    static int mineVein(ServerPlayer p, ServerLevel level, BlockPos origin, BlockState originState) {
        OreFamily family = OreFamily.of(originState);
        if (family == null || !ready(p, level) || !editable(p, level, origin)) return 0;
        var initialPick = p.getMainHandItem();
        if (!initialPick.isCorrectToolForDrops(originState)) return 0;
        var extras = vein(p, level, origin, family, initialPick);
        if (extras.isEmpty()) return 0;

        int mined = 0;
        mining = true;
        try {
            for (var pos : extras) {
                if (!p.isShiftKeyDown() || !usable(p) || !enabled(p) || !pickaxeReady(p)) break;
                if (!(level.getGameRules().get(GameRules.BLOCK_DROPS) || p.isCreative())) break;
                var currentPick = p.getMainHandItem();
                if (currentPick != initialPick) break;
                if (!editable(p, level, pos)) continue;
                var state = level.getBlockState(pos);
                if (OreFamily.of(state) != family || !currentPick.isCorrectToolForDrops(state)) continue;
                if (p.gameMode.destroyBlock(pos)) {
                    mined++;
                    level.sendParticles(ParticleTypes.CRIT,
                        pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5, 2, 0.25, 0.25, 0.25, 0.04);
                    level.sendParticles(ParticleTypes.HAPPY_VILLAGER,
                        pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5, 2, 0.25, 0.25, 0.25, 0.02);
                }
            }
        } finally {
            mining = false;
        }

        if (mined > 0) {
            level.playSound(null, origin, SoundEvents.AMETHYST_BLOCK_CHIME, SoundSource.BLOCKS, 0.5f, 1.25f);
            int total = mined + 1;
            QuickHudPanel.yieldHud(p);
            p.sendOverlayMessage(Component.literal(sanitizeOverlay("Vein Miner • Mined " + total + " " + family.label)));
        }
        return mined;
    }
}
