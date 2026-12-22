package dev.convergence;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.Commands;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.RandomizableContainer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.animal.equine.AbstractHorse;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerData;
import net.minecraft.world.entity.projectile.ProjectileUtil;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.BrewingStandBlock;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.CocoaBlock;
import net.minecraft.world.level.block.ComparatorBlock;
import net.minecraft.world.level.block.ComposterBlock;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.LayeredCauldronBlock;
import net.minecraft.world.level.block.NetherWartBlock;
import net.minecraft.world.level.block.NoteBlock;
import net.minecraft.world.level.block.RedstoneWireBlock;
import net.minecraft.world.level.block.RepeaterBlock;
import net.minecraft.world.level.block.RespawnAnchorBlock;
import net.minecraft.world.level.block.SweetBerryBushBlock;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.entity.BeehiveBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BrewingStandBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.ChiseledBookShelfBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.block.state.properties.ComparatorMode;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.core.BlockPos;

/** Server-side read-only Jade/WTHIT-style block and entity inspector for Java and Bedrock crossplay. */
final class WorldInspect {
    static final String STATE_KEY = "world_inspect_v1";
    static final int FORMAT_VERSION = 1;
    static final String ENABLED_KEY = "enabled";
    static final double INSPECT_REACH = 5.0;
    static final int HUD_INTERVAL_TICKS = 5;
    static final int HUD_REFRESH_TICKS = 30;

    private static final String[] NOTE_NAMES = {
        "F#", "G", "G#", "A", "A#", "B", "C", "C#", "D", "D#", "E", "F"
    };

    private record LastNotice(String text, int sentTick) {}
    private static final Map<UUID, LastNotice> LAST_NOTICE = new HashMap<>();

    private WorldInspect() {}

    static boolean isCurrentPlayer(ServerPlayer player) {
        return player != null && player.level().getServer().getPlayerList().getPlayer(player.getUUID()) == player;
    }

    static CompoundTag rawState(ServerPlayer player) {
        return GameModes.state(player).getCompoundOrEmpty(STATE_KEY);
    }

    /** Preserve unknown or future-format saved data rather than overwriting it. */
    static boolean writable(ServerPlayer player) {
        CompoundTag root = GameModes.state(player);
        if (!root.contains(STATE_KEY)) return true;
        CompoundTag saved = root.getCompound(STATE_KEY).orElse(null);
        if (saved == null
            || !(saved.get("format") instanceof IntTag)
            || saved.getIntOr("format", -1) != FORMAT_VERSION) {
            return false;
        }
        if (saved.contains(ENABLED_KEY)) {
            if (!(saved.get(ENABLED_KEY) instanceof ByteTag)) return false;
            byte value = saved.getByteOr(ENABLED_KEY, (byte) -1);
            if (value != 0 && value != 1) return false;
        }
        return true;
    }

    static boolean isEnabled(ServerPlayer player) {
        if (!GameModes.state(player).contains(STATE_KEY) || !writable(player)) return false;
        return rawState(player).getBooleanOr(ENABLED_KEY, false);
    }

    static int setEnabled(ServerPlayer player, boolean enabled) {
        if (!isCurrentPlayer(player)) return 0;
        if (!writable(player)) {
            CommunityServer.say(player, "Saved inspector settings need host review; existing data was preserved.");
            return 0;
        }
        CompoundTag next = rawState(player).copy();
        next.putInt("format", FORMAT_VERSION);
        next.putBoolean(ENABLED_KEY, enabled);
        GameModes.state(player).put(STATE_KEY, next);
        if (!enabled) {
            LAST_NOTICE.remove(player.getUUID());
        }
        PlayerPersistence.save(player);
        CommunityServer.say(player, "World Inspector HUD is now " + (enabled ? "ON" : "OFF") + ". Use /inspect now for a one-shot check.");
        return 1;
    }

    static int toggle(ServerPlayer player) {
        return setEnabled(player, !isEnabled(player));
    }

    static boolean inspectAllowed(ServerPlayer player) {
        if (!isCurrentPlayer(player)
            || !player.connection.isAcceptingMessages()
            || !player.isAlive()
            || player.isSpectator()
            || player.gameMode.getGameModeForPlayer() == GameType.ADVENTURE) {
            return false;
        }
        UUID id = player.getUUID();
        if (GameModes.PENDING.containsKey(id) || GameModes.OPERATOR_TRANSFERS.containsKey(id)) {
            return false;
        }
        GameModes.Mode mode = GameModes.current(player);
        if (mode != GameModes.Mode.SURVIVAL && mode != GameModes.Mode.HARDCORE && mode != GameModes.Mode.CREATIVE) {
            return false;
        }
        return mode == GameModes.of(player.level());
    }

    static int inspectNow(ServerPlayer player) {
        if (!inspectAllowed(player)) {
            CommunityServer.say(player, "World Inspector is only available in Survival, Hardcore, or Creative in that mode's world.");
            return 0;
        }
        String text = inspectTarget(player);
        if (text == null) {
            CommunityServer.say(player, "Look at a block or visible mob within 5 blocks.");
            return 0;
        }
        player.sendOverlayMessage(Component.literal(text));
        CommunityServer.say(player, text);
        return 1;
    }

    static String inspectTarget(ServerPlayer player) {
        ServerLevel level = player.level();
        Vec3 eye = player.getEyePosition();
        Vec3 look = player.getViewVector(1.0F);
        HitResult blockHit = player.pick(INSPECT_REACH, 1.0F, false);
        double maxDist = blockHit.getType() == HitResult.Type.BLOCK
            ? Math.min(INSPECT_REACH, eye.distanceTo(blockHit.getLocation()))
            : INSPECT_REACH;
        Vec3 clippedEnd = eye.add(look.scale(maxDist));
        AABB searchBox = new AABB(eye, clippedEnd).inflate(1.0);
        EntityHitResult entityHit = ProjectileUtil.getEntityHitResult(
            player,
            eye,
            clippedEnd,
            searchBox,
            entity -> entity instanceof LivingEntity
                && entity != player
                && entity.isAlive()
                && !entity.isSpectator()
                && !entity.isInvisible(),
            maxDist * maxDist
        );
        if (entityHit != null && entityHit.getEntity() instanceof LivingEntity living) {
            return formatEntity(player, living);
        }
        if (blockHit instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK) {
            return formatBlock(player, level, hit.getBlockPos());
        }
        return null;
    }

    static String formatEntity(ServerPlayer viewer, LivingEntity entity) {
        String name = entity.getDisplayName().getString();
        String hp = formatNumber(entity.getHealth()) + "/" + formatNumber(entity.getMaxHealth());
        if (entity instanceof AbstractHorse horse) {
            double speedBps = horse.getAttributeValue(Attributes.MOVEMENT_SPEED) * 42.16;
            double j = horse.getAttributeValue(Attributes.JUMP_STRENGTH);
            double jumpBlocks = Math.max(0.0,
                -0.1817584952 * j * j * j + 3.689713992 * j * j + 2.128599134 * j - 0.343930367);
            String base = name + " · HP " + hp
                + " · Speed " + formatDecimal(speedBps) + " b/s"
                + " · Jump " + formatDecimal(jumpBlocks) + " b";
            return horse.isTamed() ? base + " · Tamed" : base;
        }
        if (entity instanceof TamableAnimal pet) {
            String status;
            if (pet.isTame()) {
                status = pet.isOwnedBy(viewer) ? "Tamed (yours)" : "Tamed";
                if (pet.isOrderedToSit()) status += " · Sitting";
            } else {
                status = "Wild";
            }
            return name + " · HP " + hp + " · " + status;
        }
        if (entity instanceof Villager villager) {
            VillagerData data = villager.getVillagerData();
            String profession = data.profession().unwrapKey()
                .map(key -> titleCase(key.identifier().getPath()))
                .orElse("Villager");
            return profession + " (Lv " + data.level() + ") · HP " + hp;
        }
        double armor = entity.getAttributeValue(Attributes.ARMOR);
        if (armor > 0.0) {
            return name + " · HP " + hp + " · Armor " + formatNumber(armor);
        }
        return name + " · HP " + hp;
    }

    static String formatBlock(ServerPlayer player, ServerLevel level, BlockPos pos) {
        if (level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == null
            || !level.getWorldBorder().isWithinBounds(pos)
            || !level.mayInteract(player, pos)) {
            return null;
        }
        BlockState state = level.getBlockState(pos);
        Block block = state.getBlock();
        String name = block.getName().getString();

        if (block instanceof CropBlock crop) {
            return formatAge(name, crop.getAge(state), crop.getMaxAge());
        }
        if (block instanceof NetherWartBlock) {
            return formatAge(name, state.getValue(NetherWartBlock.AGE), NetherWartBlock.MAX_AGE);
        }
        if (block instanceof CocoaBlock) {
            return formatAge(name, state.getValue(CocoaBlock.AGE), CocoaBlock.MAX_AGE);
        }
        if (block instanceof SweetBerryBushBlock) {
            return formatAge(name, state.getValue(SweetBerryBushBlock.AGE), SweetBerryBushBlock.MAX_AGE);
        }
        if (block instanceof ComposterBlock) {
            int levelVal = state.getValue(ComposterBlock.LEVEL);
            return levelVal >= ComposterBlock.READY
                ? name + " · Ready ✓"
                : name + " · " + levelVal + "/" + ComposterBlock.READY;
        }
        if (block instanceof RespawnAnchorBlock) {
            int charges = state.getValue(RespawnAnchorBlock.CHARGE);
            return name + " · " + charges + "/" + RespawnAnchorBlock.MAX_CHARGES + " charges";
        }
        if (block instanceof LayeredCauldronBlock) {
            int fill = state.getValue(LayeredCauldronBlock.LEVEL);
            return name + " · " + fill + "/" + LayeredCauldronBlock.MAX_FILL_LEVEL;
        }
        if (block instanceof NoteBlock) {
            int note = state.getValue(NoteBlock.NOTE);
            String noteLabel = noteName(note);
            String instrument = titleCase(state.getValue(NoteBlock.INSTRUMENT).getSerializedName());
            String base = name + " · " + noteLabel + " (" + instrument + ")";
            return state.getValue(NoteBlock.POWERED) ? base + " · Powered" : base;
        }
        if (block instanceof RedstoneWireBlock) {
            return name + " · Power " + state.getValue(RedstoneWireBlock.POWER) + "/15";
        }
        if (block instanceof RepeaterBlock) {
            int delay = state.getValue(RepeaterBlock.DELAY);
            String base = name + " · Delay " + delay + (delay == 1 ? " tick" : " ticks");
            return state.getValue(RepeaterBlock.LOCKED) ? base + " · Locked" : base;
        }
        if (block instanceof ComparatorBlock) {
            ComparatorMode mode = state.getValue(ComparatorBlock.MODE);
            return name + " · " + (mode == ComparatorMode.SUBTRACT ? "Subtract" : "Compare");
        }

        BlockEntity be = level.getBlockEntity(pos);
        if (be instanceof BeehiveBlockEntity hive) {
            int bees = hive.getOccupantCount();
            int honey = BeehiveBlockEntity.getHoneyLevel(state);
            String base = name + " · Bees " + bees + "/" + BeehiveBlockEntity.MAX_OCCUPANTS + " · Honey " + honey + "/5";
            return hive.isSedated() ? base + " · Sedated" : base;
        }
        if (be instanceof ChiseledBookShelfBlockEntity shelf) {
            return name + " · " + shelf.count() + "/" + ChiseledBookShelfBlockEntity.MAX_BOOKS_IN_STORAGE + " books";
        }
        if (be instanceof ChestBlockEntity chest && block instanceof ChestBlock chestBlock) {
            return formatChest(player, level, pos, state, chestBlock, chest, name);
        }
        if (be instanceof AbstractFurnaceBlockEntity furnace) {
            return formatFurnace(player, state, furnace, name);
        }
        if (be instanceof BrewingStandBlockEntity stand) {
            return formatBrewingStand(player, state, stand, name);
        }
        if (be instanceof BaseContainerBlockEntity container) {
            return formatGenericContainer(player, container, name);
        }
        return name;
    }

    private static String formatChest(
        ServerPlayer player,
        ServerLevel level,
        BlockPos pos,
        BlockState state,
        ChestBlock chestBlock,
        ChestBlockEntity chest,
        String name
    ) {
        if (chest.getLootTable() != null) {
            return name + " · Unopened loot container";
        }
        if (chest.isLocked() || !chest.canOpen(player)) {
            return name + " · Locked";
        }
        if (state.getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
            BlockPos otherPos = ChestBlock.getConnectedBlockPos(pos, state);
            if (level.getChunkSource().getChunkNow(otherPos.getX() >> 4, otherPos.getZ() >> 4) == null
                || !level.getWorldBorder().isWithinBounds(otherPos)
                || !level.mayInteract(player, otherPos)) {
                return name + " · Paired half unavailable";
            }
            if (!(level.getBlockEntity(otherPos) instanceof ChestBlockEntity other)) {
                return name + " · Paired half unavailable";
            }
            if (other.getLootTable() != null) {
                return name + " · Unopened loot container";
            }
            if (other.isLocked() || !other.canOpen(player)) {
                return name + " · Locked";
            }
        }
        Container container = ChestBlock.getContainer(chestBlock, state, level, pos, false);
        if (container == null) {
            return name + " · Blocked";
        }
        return summarizeContainer(container, name);
    }

    private static String formatFurnace(
        ServerPlayer player,
        BlockState state,
        AbstractFurnaceBlockEntity furnace,
        String name
    ) {
        if (furnace.isLocked() || !furnace.canOpen(player)) {
            return name + " · Locked";
        }
        boolean lit = state.hasProperty(AbstractFurnaceBlock.LIT) && state.getValue(AbstractFurnaceBlock.LIT);
        String status = lit ? "Lit" : "Idle";
        List<String> parts = new ArrayList<>();
        ItemStack input = furnace.getItem(0);
        ItemStack fuel = furnace.getItem(1);
        ItemStack result = furnace.getItem(2);
        if (!input.isEmpty()) parts.add("In: " + input.getCount() + "x " + input.getHoverName().getString());
        if (!fuel.isEmpty()) parts.add("Fuel: " + fuel.getCount() + "x " + fuel.getHoverName().getString());
        if (!result.isEmpty()) parts.add("Out: " + result.getCount() + "x " + result.getHoverName().getString());
        return parts.isEmpty() ? name + " · " + status : name + " · " + status + " · " + String.join(", ", parts);
    }

    private static String formatBrewingStand(
        ServerPlayer player,
        BlockState state,
        BrewingStandBlockEntity stand,
        String name
    ) {
        if (stand.isLocked() || !stand.canOpen(player)) {
            return name + " · Locked";
        }
        int bottles = 0;
        for (int i = 0; i < 3; i++) {
            boolean hasBottle = i < BrewingStandBlock.HAS_BOTTLE.length
                && state.hasProperty(BrewingStandBlock.HAS_BOTTLE[i])
                && state.getValue(BrewingStandBlock.HAS_BOTTLE[i]);
            if (hasBottle || !stand.getItem(i).isEmpty()) {
                bottles++;
            }
        }
        List<String> parts = new ArrayList<>();
        parts.add(bottles + "/3 bottles");
        ItemStack ingredient = stand.getItem(3);
        ItemStack fuel = stand.getItem(4);
        if (!ingredient.isEmpty()) parts.add("Reagent: " + ingredient.getHoverName().getString());
        if (!fuel.isEmpty()) parts.add("Fuel: " + fuel.getCount() + "x " + fuel.getHoverName().getString());
        return name + " · " + String.join(" · ", parts);
    }

    private static String formatGenericContainer(ServerPlayer player, BaseContainerBlockEntity container, String name) {
        if (container instanceof RandomizableContainer rc && rc.getLootTable() != null) {
            return name + " · Unopened loot container";
        }
        if (container.isLocked() || !container.canOpen(player)) {
            return name + " · Locked";
        }
        return summarizeContainer(container, name);
    }

    private static String summarizeContainer(Container container, String name) {
        int total = container.getContainerSize();
        int used = 0;
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (int i = 0; i < total; i++) {
            ItemStack stack = container.getItem(i);
            if (stack.isEmpty()) continue;
            used++;
            String label = stack.getHoverName().getString();
            counts.merge(label, stack.getCount(), Integer::sum);
        }
        if (used == 0) {
            return name + " · Empty (0/" + total + " slots)";
        }
        List<Map.Entry<String, Integer>> top = counts.entrySet().stream()
            .sorted(Map.Entry.<String, Integer>comparingByValue(Comparator.reverseOrder())
                .thenComparing(Map.Entry.comparingByKey()))
            .limit(3)
            .toList();
        List<String> summary = new ArrayList<>(top.size());
        for (Map.Entry<String, Integer> entry : top) {
            summary.add(entry.getValue() + "x " + entry.getKey());
        }
        String suffix = counts.size() > 3 ? ", +" + (counts.size() - 3) + " more" : "";
        return name + " · " + used + "/" + total + " slots · " + String.join(", ", summary) + suffix;
    }

    private static String formatAge(String name, int age, int maxAge) {
        if (age >= maxAge) {
            return name + " · Mature ✓";
        }
        int pct = maxAge > 0 ? Math.round((age * 100.0F) / maxAge) : 100;
        return name + " · " + pct + "% (" + age + "/" + maxAge + ")";
    }

    static String noteName(int note) {
        int clamped = Math.max(0, Math.min(24, note));
        return NOTE_NAMES[clamped % 12] + (3 + (clamped + 6) / 12);
    }

    private static String formatNumber(double value) {
        long rounded = Math.round(value);
        if (Math.abs(value - rounded) < 0.05) {
            return Long.toString(rounded);
        }
        return formatDecimal(value);
    }

    private static String formatDecimal(double value) {
        return String.format(Locale.ROOT, "%.2f", value);
    }

    private static String titleCase(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String[] parts = raw.split("[_ ]+");
        StringBuilder out = new StringBuilder();
        for (String part : parts) {
            if (part.isEmpty()) continue;
            if (!out.isEmpty()) out.append(' ');
            out.append(Character.toUpperCase(part.charAt(0)));
            if (part.length() > 1) out.append(part.substring(1).toLowerCase(Locale.ROOT));
        }
        return out.toString();
    }

    static void tickServer(MinecraftServer server) {
        int tick = server.getTickCount();
        if (tick % HUD_INTERVAL_TICKS != 0) return;
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            UUID id = player.getUUID();
            if (!isEnabled(player) || !inspectAllowed(player) || !InfinityJourney.emptyScreen(player)) {
                LAST_NOTICE.remove(id);
                continue;
            }
            String text = inspectTarget(player);
            if (text == null) {
                LAST_NOTICE.remove(id);
                continue;
            }
            LastNotice previous = LAST_NOTICE.get(id);
            if (previous == null || !previous.text().equals(text) || tick - previous.sentTick() >= HUD_REFRESH_TICKS) {
                LAST_NOTICE.put(id, new LastNotice(text, tick));
                player.sendOverlayMessage(Component.literal(text));
            }
        }
    }

    static void clearCacheFor(UUID uuid) {
        LAST_NOTICE.remove(uuid);
    }

    static boolean hasCachedNotice(UUID uuid) {
        return LAST_NOTICE.containsKey(uuid);
    }

    static void register() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
            dispatcher.register(Commands.literal("inspect")
                .executes(ctx -> {
                    ServerPlayer player = ctx.getSource().getPlayer();
                    return player == null ? 0 : toggle(player);
                })
                .then(Commands.literal("on").executes(ctx -> {
                    ServerPlayer player = ctx.getSource().getPlayer();
                    return player == null ? 0 : setEnabled(player, true);
                }))
                .then(Commands.literal("off").executes(ctx -> {
                    ServerPlayer player = ctx.getSource().getPlayer();
                    return player == null ? 0 : setEnabled(player, false);
                }))
                .then(Commands.literal("now").executes(ctx -> {
                    ServerPlayer player = ctx.getSource().getPlayer();
                    return player == null ? 0 : inspectNow(player);
                }))));
        ServerTickEvents.END_SERVER_TICK.register(WorldInspect::tickServer);
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> LAST_NOTICE.remove(handler.player.getUUID()));
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> LAST_NOTICE.clear());
    }
}
