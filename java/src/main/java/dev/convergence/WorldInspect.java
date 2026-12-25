package dev.convergence;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.Container;
import net.minecraft.world.RandomizableContainer;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.animal.camel.Camel;
import net.minecraft.world.entity.animal.equine.AbstractHorse;
import net.minecraft.world.entity.animal.equine.Llama;
import net.minecraft.world.entity.monster.Shulker;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerData;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.ProjectileUtil;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.CocoaBlock;
import net.minecraft.world.level.block.ComparatorBlock;
import net.minecraft.world.level.block.ComposterBlock;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.InfestedBlock;
import net.minecraft.world.level.block.LayeredCauldronBlock;
import net.minecraft.world.level.block.NetherWartBlock;
import net.minecraft.world.level.block.NoteBlock;
import net.minecraft.world.level.block.RedstoneWireBlock;
import net.minecraft.world.level.block.RepeaterBlock;
import net.minecraft.world.level.block.RespawnAnchorBlock;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.level.block.SweetBerryBushBlock;
import net.minecraft.world.level.block.TrappedChestBlock;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.entity.BeehiveBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BrewingStandBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.ChiseledBookShelfBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.block.state.properties.ComparatorMode;
import net.minecraft.world.level.block.state.properties.NoteBlockInstrument;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/** Server-side read-only Jade/WTHIT-style block and entity inspector for Java and Bedrock crossplay. */
final class WorldInspect {
    static final String STATE_KEY = "world_inspect_v1";
    static final int FORMAT_VERSION = 1;
    static final String ENABLED_KEY = "enabled";
    static final double INSPECT_REACH = 5.0;
    static final int HUD_INTERVAL_TICKS = 5;
    static final int HUD_REFRESH_TICKS = 30;
    static final int MAX_NAME_LEN = 28;
    static final int MAX_HUD_LEN = 120;

    private static final Pattern SECTION_CODE = Pattern.compile("§.");
    private static final Pattern CONTROL_CHARS = Pattern.compile("[\\u0000-\\u001F\\u007F-\\u009F\\u00AD\\u034F\\u061C\\u180E\\u200B-\\u200F\\u2028-\\u202F\\u2060-\\u206F\\uFEFF]+");
    private static final Pattern MULTI_SPACE = Pattern.compile(" {2,}");

    private static final String[] NOTE_NAMES = {
        "F#", "G", "G#", "A", "A#", "B", "C", "C#", "D", "D#", "E", "F"
    };

    private static final class StackKey {
        final ItemStack sample;
        final int hash;

        StackKey(ItemStack stack) {
            this.sample = stack.copyWithCount(1);
            this.hash = ItemStack.hashItemAndComponents(this.sample);
        }

        @Override public int hashCode() {
            return hash;
        }

        @Override public boolean equals(Object obj) {
            return obj instanceof StackKey other && ItemStack.isSameItemSameComponents(sample, other.sample);
        }
    }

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
        if (isEnabled(player) == enabled) {
            if (!enabled) {
                LAST_NOTICE.remove(player.getUUID());
            }
            CommunityServer.say(player, "World Inspector HUD is already " + (enabled ? "ON" : "OFF") + ".");
            return 1;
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

    private static GameModes.Mode safeMode(ServerPlayer player) {
        try {
            return GameModes.current(player);
        } catch (IllegalStateException ignored) {
            return null;
        }
    }

    static boolean inspectAllowed(ServerPlayer player) {
        if (!ServerMenu.allowed(player)
            || player.gameMode.getGameModeForPlayer() == GameType.ADVENTURE) {
            return false;
        }
        GameModes.Mode mode = safeMode(player);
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
        QuickHudPanel.yieldHud(player);
        player.sendOverlayMessage(Component.literal(text));
        CommunityServer.say(player, text);
        return 1;
    }

    static boolean rayChunksLoaded(ServerLevel level, Vec3 start, Vec3 end) {
        if (!Double.isFinite(start.x) || !Double.isFinite(start.y) || !Double.isFinite(start.z)
            || !Double.isFinite(end.x) || !Double.isFinite(end.y) || !Double.isFinite(end.z)) {
            return false;
        }
        if (level.getChunkSource().getChunkNow(Mth.floor(start.x) >> 4, Mth.floor(start.z) >> 4) == null
            || level.getChunkSource().getChunkNow(Mth.floor(end.x) >> 4, Mth.floor(end.z) >> 4) == null) {
            return false;
        }
        boolean[] missing = {false};
        BlockGetter.traverseBlocks(start, end, level, (world, pos) -> {
            if (level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == null) {
                missing[0] = true;
                return Boolean.FALSE;
            }
            return null;
        }, world -> Boolean.TRUE);
        return !missing[0];
    }

    private static BlockHitResult clipLava(ServerLevel level, Vec3 start, Vec3 end, boolean[] unloaded) {
        BlockHitResult hit = BlockGetter.traverseBlocks(start, end, level, (world, pos) -> {
            if (world.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == null) {
                unloaded[0] = true;
                return BlockHitResult.miss(end, Direction.UP, pos);
            }
            FluidState fluid = world.getFluidState(pos);
            if (!fluid.is(FluidTags.LAVA)) return null;
            return fluid.getShape(world, pos).clip(start, end, pos);
        }, world -> null);
        return unloaded[0] ? null : hit;
    }

    static boolean spatialAllowed(ServerPlayer player, ServerLevel level, BlockPos pos) {
        return level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) != null
            && level.getWorldBorder().isWithinBounds(pos)
            && level.mayInteract(player, pos);
    }

    static String inspectTarget(ServerPlayer player) {
        ServerLevel level = player.level();
        Vec3 eye = player.getEyePosition();
        Vec3 look = player.getViewVector(1.0F);
        Vec3 maxEnd = eye.add(look.scale(INSPECT_REACH));
        if (!rayChunksLoaded(level, eye, maxEnd)) {
            return null;
        }

        BlockHitResult blockHit = level.clip(new ClipContext(
            eye, maxEnd, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
        BlockHitResult effectiveHit = blockHit;
        double maxDist = blockHit.getType() == HitResult.Type.BLOCK
            ? Math.min(INSPECT_REACH, eye.distanceTo(blockHit.getLocation()))
            : INSPECT_REACH;
        Vec3 blockEnd = blockHit.getType() == HitResult.Type.BLOCK ? blockHit.getLocation() : maxEnd;
        if (blockHit.getType() == HitResult.Type.BLOCK && !rayChunksLoaded(level, eye, blockEnd)) {
            return null;
        }
        boolean[] lavaUnloaded = {false};
        BlockHitResult lavaHit = clipLava(level, eye, blockEnd, lavaUnloaded);
        if (lavaUnloaded[0]) {
            return null;
        }
        if (lavaHit != null) {
            double lavaDist = Math.min(INSPECT_REACH, eye.distanceTo(lavaHit.getLocation()));
            if (lavaDist <= maxDist) {
                maxDist = lavaDist;
                effectiveHit = lavaHit;
            }
        }

        Vec3 clippedEnd = eye.add(look.scale(maxDist));
        AABB searchBox = new AABB(eye, clippedEnd).inflate(1.0);
        EntityHitResult entityHit = ProjectileUtil.getEntityHitResult(
            player,
            eye,
            clippedEnd,
            searchBox,
            entity -> entity instanceof LivingEntity living
                && entity != player
                && entity.isAlive()
                && !entity.isSpectator()
                && !entity.isInvisible()
                && !living.hasEffect(MobEffects.INVISIBILITY)
                && !(entity instanceof Player targetPlayer && targetPlayer.isDiscrete()),
            maxDist * maxDist
        );
        if (entityHit != null && entityHit.getEntity() instanceof LivingEntity living) {
            if (!spatialAllowed(player, level, living.blockPosition())) {
                return null;
            }
            return formatEntity(player, living);
        }
        if (effectiveHit.getType() == HitResult.Type.BLOCK) {
            return formatBlock(player, level, effectiveHit.getBlockPos());
        }
        return null;
    }

    static String formatEntity(ServerPlayer viewer, LivingEntity entity) {
        if (entity instanceof Player targetPlayer) {
            if (targetPlayer.isDiscrete()) {
                return null;
            }
            String display = sanitize(targetPlayer.getDisplayName().getString(), MAX_NAME_LEN);
            if (display.isEmpty()) {
                display = sanitize(targetPlayer.getGameProfile().name(), MAX_NAME_LEN);
            }
            return capHud(display);
        }
        String name = sanitize(entity.getDisplayName().getString(), MAX_NAME_LEN);
        if (name.isEmpty()) {
            name = sanitize(entity.getType().getDescription().getString(), MAX_NAME_LEN);
        }
        String hp = formatHealth(entity.getHealth()) + "/" + formatHealth(entity.getMaxHealth());
        if (entity instanceof AbstractHorse horse) {
            if (horse instanceof Llama || horse instanceof Camel) {
                String base = name + " · HP " + hp;
                return capHud(horse.isTamed() ? base + " · Tamed" : base);
            }
            double speedBps = horse.getAttributeValue(Attributes.MOVEMENT_SPEED) * 42.16;
            double j = horse.getAttributeValue(Attributes.JUMP_STRENGTH);
            double jumpBlocks = Math.max(0.0,
                -0.1817584952 * j * j * j + 3.689713992 * j * j + 2.128599134 * j - 0.343930367);
            String base = name + " · HP " + hp
                + " · ~Speed " + formatDecimal(speedBps) + " b/s"
                + " · ~Jump " + formatDecimal(jumpBlocks) + " b";
            return capHud(horse.isTamed() ? base + " · Tamed" : base);
        }
        if (entity instanceof TamableAnimal pet) {
            String status;
            if (pet.isTame()) {
                status = pet.isOwnedBy(viewer) ? "Tamed (yours)" : "Tamed";
                if (pet.isOrderedToSit()) status += " · Sitting";
            } else {
                status = "Wild";
            }
            return capHud(name + " · HP " + hp + " · " + status);
        }
        if (entity instanceof Villager villager) {
            VillagerData data = villager.getVillagerData();
            String path = data.profession().unwrapKey()
                .map(key -> key.identifier().getPath())
                .orElse("none");
            String profession = "none".equals(path) ? "Villager" : titleCase(path);
            String custom = villager.getCustomName() == null ? "" : sanitize(villager.getCustomName().getString(), MAX_NAME_LEN);
            String label = !custom.isEmpty() && !custom.equals(profession) ? custom + " (" + profession + ")" : profession;
            return capHud(label + " (Lv " + data.level() + ") · HP " + hp);
        }
        double armor = entity.getAttributeValue(Attributes.ARMOR);
        if (armor > 0.0) {
            return capHud(name + " · HP " + hp + " · Armor " + formatNumber(armor));
        }
        return capHud(name + " · HP " + hp);
    }

    static String formatBlock(ServerPlayer player, ServerLevel level, BlockPos pos) {
        if (!spatialAllowed(player, level, pos)) {
            return null;
        }
        BlockState state = level.getBlockState(pos);
        Block block = state.getBlock();
        if (safeMode(player) != GameModes.Mode.CREATIVE
            && (block == Blocks.BARRIER || block == Blocks.STRUCTURE_VOID || block == Blocks.LIGHT)) {
            return null;
        }
        if (block instanceof InfestedBlock infested) {
            return capHud(sanitize(infested.getHostBlock().getName().getString(), MAX_NAME_LEN));
        }
        if (block instanceof TrappedChestBlock) {
            return capHud(sanitize(Blocks.CHEST.getName().getString(), MAX_NAME_LEN));
        }

        String name = sanitize(block.getName().getString(), MAX_NAME_LEN);
        if (block instanceof CropBlock crop) {
            return capHud(formatAge(name, crop.getAge(state), crop.getMaxAge()));
        }
        if (block instanceof NetherWartBlock) {
            return capHud(formatAge(name, state.getValue(NetherWartBlock.AGE), NetherWartBlock.MAX_AGE));
        }
        if (block instanceof CocoaBlock) {
            return capHud(formatAge(name, state.getValue(CocoaBlock.AGE), CocoaBlock.MAX_AGE));
        }
        if (block instanceof SweetBerryBushBlock) {
            return capHud(formatAge(name, state.getValue(SweetBerryBushBlock.AGE), SweetBerryBushBlock.MAX_AGE));
        }
        if (block instanceof ComposterBlock) {
            int levelVal = state.getValue(ComposterBlock.LEVEL);
            return capHud(levelVal >= ComposterBlock.READY
                ? name + " · Ready ✓"
                : name + " · " + levelVal + "/" + ComposterBlock.READY);
        }
        if (block instanceof RespawnAnchorBlock) {
            int charges = state.getValue(RespawnAnchorBlock.CHARGE);
            return capHud(name + " · " + charges + "/" + RespawnAnchorBlock.MAX_CHARGES + " charges");
        }
        if (block instanceof LayeredCauldronBlock) {
            int fill = state.getValue(LayeredCauldronBlock.LEVEL);
            return capHud(name + " · " + fill + "/" + LayeredCauldronBlock.MAX_FILL_LEVEL);
        }
        if (block instanceof NoteBlock) {
            int note = state.getValue(NoteBlock.NOTE);
            NoteBlockInstrument instrument = state.getValue(NoteBlock.INSTRUMENT);
            String instrumentName = titleCase(instrument.getSerializedName());
            String base = instrument.isTunable()
                ? name + " · " + noteName(note) + " (" + instrumentName + ")"
                : name + " · (" + instrumentName + ")";
            return capHud(state.getValue(NoteBlock.POWERED) ? base + " · Powered" : base);
        }
        if (block instanceof RedstoneWireBlock) {
            return capHud(name + " · Power " + state.getValue(RedstoneWireBlock.POWER) + "/15");
        }
        if (block instanceof RepeaterBlock) {
            int delay = state.getValue(RepeaterBlock.DELAY);
            String base = name + " · Delay " + delay + (delay == 1 ? " redstone tick" : " redstone ticks");
            return capHud(state.getValue(RepeaterBlock.LOCKED) ? base + " · Locked" : base);
        }
        if (block instanceof ComparatorBlock) {
            ComparatorMode mode = state.getValue(ComparatorBlock.MODE);
            return capHud(name + " · " + (mode == ComparatorMode.SUBTRACT ? "Subtract" : "Compare"));
        }

        BlockEntity be = level.getBlockEntity(pos);
        if (be instanceof BeehiveBlockEntity hive) {
            int bees = hive.getOccupantCount();
            int honey = BeehiveBlockEntity.getHoneyLevel(state);
            String base = name + " · Bees " + bees + "/" + BeehiveBlockEntity.MAX_OCCUPANTS + " · Honey " + honey + "/5";
            return capHud(hive.isSedated() ? base + " · Sedated" : base);
        }
        if (be instanceof ChiseledBookShelfBlockEntity shelf) {
            return capHud(name + " · " + shelf.count() + "/" + ChiseledBookShelfBlockEntity.MAX_BOOKS_IN_STORAGE + " books");
        }
        if (be instanceof ChestBlockEntity chest && block instanceof ChestBlock chestBlock) {
            return capHud(formatChest(player, level, pos, state, chestBlock, chest, name));
        }
        if (be instanceof ShulkerBoxBlockEntity shulker && block instanceof ShulkerBoxBlock) {
            return capHud(formatShulkerBox(player, level, pos, state, shulker, name));
        }
        if (be instanceof AbstractFurnaceBlockEntity furnace) {
            return capHud(formatFurnace(player, state, furnace, name));
        }
        if (be instanceof BrewingStandBlockEntity stand) {
            return capHud(formatBrewingStand(player, stand, name));
        }
        if (be instanceof BaseContainerBlockEntity container) {
            return capHud(formatGenericContainer(player, container, name));
        }
        return capHud(name);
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
            if (!spatialAllowed(player, level, otherPos)) {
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

    private static String formatShulkerBox(
        ServerPlayer player,
        ServerLevel level,
        BlockPos pos,
        BlockState state,
        ShulkerBoxBlockEntity shulker,
        String name
    ) {
        if (shulker.getLootTable() != null) {
            return name + " · Unopened loot container";
        }
        if (shulker.isLocked() || !shulker.canOpen(player)) {
            return name + " · Locked";
        }
        if (shulker.getAnimationStatus() == ShulkerBoxBlockEntity.AnimationStatus.CLOSED) {
            Direction facing = state.getValue(ShulkerBoxBlock.FACING);
            BlockPos lidPos = pos.relative(facing);
            if (level.getChunkSource().getChunkNow(lidPos.getX() >> 4, lidPos.getZ() >> 4) == null) {
                return name + " · Blocked";
            }
            AABB lidSpace = Shulker.getProgressDeltaAabb(1.0F, facing, 0.0F, 0.5F, Vec3.atBottomCenterOf(pos))
                .deflate(1.0E-6);
            if (!level.noCollision(lidSpace)) {
                return name + " · Blocked";
            }
        }
        return summarizeContainer(shulker, name);
    }

    private record LabeledSlot(String prefix, ItemStack stack) {}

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
        List<LabeledSlot> slots = new ArrayList<>();
        ItemStack input = furnace.getItem(0);
        ItemStack fuel = furnace.getItem(1);
        ItemStack result = furnace.getItem(2);
        if (!input.isEmpty()) slots.add(new LabeledSlot("In: " + input.getCount() + "x ", input));
        if (!fuel.isEmpty()) slots.add(new LabeledSlot("Fuel: " + fuel.getCount() + "x ", fuel));
        if (!result.isEmpty()) slots.add(new LabeledSlot("Out: " + result.getCount() + "x ", result));
        return formatLabeledSlots(name + " · " + status, ", ", slots);
    }

    private static String formatBrewingStand(
        ServerPlayer player,
        BrewingStandBlockEntity stand,
        String name
    ) {
        if (stand.isLocked() || !stand.canOpen(player)) {
            return name + " · Locked";
        }
        int bottles = 0;
        for (int i = 0; i < 3; i++) {
            if (!stand.getItem(i).isEmpty()) {
                bottles++;
            }
        }
        List<LabeledSlot> slots = new ArrayList<>();
        ItemStack ingredient = stand.getItem(3);
        ItemStack fuel = stand.getItem(4);
        if (!ingredient.isEmpty()) slots.add(new LabeledSlot("Reagent: ", ingredient));
        if (!fuel.isEmpty()) slots.add(new LabeledSlot("Fuel: " + fuel.getCount() + "x ", fuel));
        return formatLabeledSlots(name + " · " + bottles + "/3 bottles", " · ", slots);
    }

    private static String formatLabeledSlots(String header, String entrySep, List<LabeledSlot> slots) {
        if (slots.isEmpty()) {
            return header;
        }
        StringBuilder out = new StringBuilder(header);
        int included = 0;
        for (int i = 0; i < slots.size(); i++) {
            LabeledSlot slot = slots.get(i);
            String sep = included == 0 ? " · " : entrySep;
            int remainingAfter = slots.size() - (included + 1);
            String suffixAfter = remainingAfter > 0 ? entrySep + "+" + remainingAfter + " more" : "";
            int used = out.toString().codePointCount(0, out.length())
                + sep.codePointCount(0, sep.length())
                + suffixAfter.codePointCount(0, suffixAfter.length());
            String fitted = fitStackEntry(slot.prefix(), slot.stack(), MAX_HUD_LEN - used);
            if (fitted != null) {
                out.append(sep).append(fitted);
                included++;
            } else if (included == 0) {
                String base = sanitize(slot.stack().getItem().getName(slot.stack()).getString(), MAX_NAME_LEN);
                if (base.isEmpty()) base = "Item";
                return capHud(header + " · " + slot.prefix() + base + suffixAfter);
            } else {
                break;
            }
        }
        int remaining = slots.size() - included;
        if (remaining > 0) {
            out.append(entrySep).append("+").append(remaining).append(" more");
        }
        return out.toString();
    }

    private static String fitStackEntry(String prefix, ItemStack stack, int budget) {
        String full = prefix + formatStackLabel(stack);
        if (full.codePointCount(0, full.length()) <= budget) {
            return full;
        }
        String base = sanitize(stack.getItem().getName(stack).getString(), MAX_NAME_LEN);
        if (base.isEmpty()) base = "Item";
        String hover = sanitize(stack.getHoverName().getString(), MAX_NAME_LEN);
        boolean renamed = stack.getCustomName() != null || stack.has(DataComponents.WRITTEN_BOOK_CONTENT);
        if (renamed && !hover.isEmpty() && !hover.equals(base)) {
            String tag = " (" + base + ")";
            int fixedLen = prefix.codePointCount(0, prefix.length()) + tag.codePointCount(0, tag.length());
            int hoverBudget = budget - fixedLen;
            if (hoverBudget >= 2) {
                return prefix + truncateCodePoints(hover, hoverBudget) + tag;
            }
        }
        String plain = prefix + base;
        if (plain.codePointCount(0, plain.length()) <= budget) {
            return plain;
        }
        return null;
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

    private static String formatStackLabel(ItemStack stack) {
        String base = sanitize(stack.getItem().getName(stack).getString(), MAX_NAME_LEN);
        if (base.isEmpty()) base = "Item";
        String hover = sanitize(stack.getHoverName().getString(), MAX_NAME_LEN);
        boolean renamed = stack.getCustomName() != null || stack.has(DataComponents.WRITTEN_BOOK_CONTENT);
        if (renamed) {
            if (hover.isEmpty() || hover.equals(base)) {
                return base;
            }
            return hover + " (" + base + ")";
        }
        return hover.isEmpty() ? base : hover;
    }

    private static String formatFirstEntryFit(String prefix, int count, ItemStack sample, String baseLabel, String moreSuffix) {
        String full = prefix + count + "x " + baseLabel + moreSuffix;
        if (full.codePointCount(0, full.length()) <= MAX_HUD_LEN) {
            return full;
        }
        String base = sanitize(sample.getItem().getName(sample).getString(), MAX_NAME_LEN);
        if (base.isEmpty()) base = "Item";
        String tag = " (" + base + ")";
        boolean renamed = sample.getCustomName() != null || sample.has(DataComponents.WRITTEN_BOOK_CONTENT);
        if (renamed && baseLabel.endsWith(tag)) {
            int budget = MAX_HUD_LEN - (prefix + count + "x " + tag + moreSuffix).codePointCount(0, (prefix + count + "x " + tag + moreSuffix).length());
            if (budget >= 2) {
                String trimmedHover = truncateCodePoints(baseLabel.substring(0, baseLabel.length() - tag.length()), budget);
                return prefix + count + "x " + trimmedHover + tag + moreSuffix;
            }
            return prefix + count + "x " + base + moreSuffix;
        }
        return capHud(full);
    }

    private static String summarizeContainer(Container container, String name) {
        int total = container.getContainerSize();
        int used = 0;
        Map<StackKey, Integer> counts = new LinkedHashMap<>();
        Map<StackKey, String> labels = new HashMap<>();
        for (int i = 0; i < total; i++) {
            ItemStack stack = container.getItem(i);
            if (stack.isEmpty()) continue;
            used++;
            StackKey key = new StackKey(stack);
            counts.merge(key, stack.getCount(), Integer::sum);
            labels.computeIfAbsent(key, k -> formatStackLabel(stack));
        }
        if (used == 0) {
            return name + " · Empty (0/" + total + " slots)";
        }
        List<Map.Entry<StackKey, Integer>> top = counts.entrySet().stream()
            .sorted(Map.Entry.<StackKey, Integer>comparingByValue(Comparator.reverseOrder())
                .thenComparing(entry -> labels.get(entry.getKey())))
            .limit(3)
            .toList();
        String prefix = name + " · " + used + "/" + total + " slots · ";
        StringBuilder out = new StringBuilder(prefix);
        int included = 0;
        for (int i = 0; i < top.size(); i++) {
            Map.Entry<StackKey, Integer> entry = top.get(i);
            String part = entry.getValue() + "x " + labels.get(entry.getKey());
            String sep = included == 0 ? "" : ", ";
            int remainingAfter = counts.size() - (included + 1);
            String suffixAfter = remainingAfter > 0 ? ", +" + remainingAfter + " more" : "";
            String candidate = out.toString() + sep + part + suffixAfter;
            if (candidate.codePointCount(0, candidate.length()) <= MAX_HUD_LEN) {
                out.append(sep).append(part);
                included++;
            } else if (included == 0) {
                String moreSuffix = counts.size() > 1 ? ", +" + (counts.size() - 1) + " more" : "";
                return formatFirstEntryFit(prefix, entry.getValue(), entry.getKey().sample, labels.get(entry.getKey()), moreSuffix);
            } else {
                break;
            }
        }
        int remaining = counts.size() - included;
        if (remaining > 0) {
            out.append(", +").append(remaining).append(" more");
        }
        return out.toString();
    }

    static String truncateCodePoints(String raw, int maxCodePoints) {
        if (raw == null || raw.isEmpty() || maxCodePoints <= 0) return "";
        if (raw.codePointCount(0, raw.length()) <= maxCodePoints) return raw;
        if (maxCodePoints == 1) return "…";
        int end = raw.offsetByCodePoints(0, maxCodePoints - 1);
        return raw.substring(0, end).trim() + "…";
    }

    static String sanitize(String raw, int maxLen) {
        if (raw == null || raw.isEmpty()) return "";
        String cleaned = SECTION_CODE.matcher(raw).replaceAll("");
        cleaned = cleaned.replace("§", "");
        cleaned = CONTROL_CHARS.matcher(cleaned).replaceAll(" ");
        cleaned = MULTI_SPACE.matcher(cleaned).replaceAll(" ").trim();
        return truncateCodePoints(cleaned, maxLen);
    }

    static String capHud(String text) {
        if (text == null) return null;
        return truncateCodePoints(text, MAX_HUD_LEN);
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

    private static String formatHealth(double value) {
        if (value > 0.0 && value < 0.1) {
            return "0.1";
        }
        return formatNumber(value);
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
            if (!isEnabled(player)
                || !inspectAllowed(player)
                || !InfinityJourney.emptyScreen(player)
                || ConcertStage.current(player) != null) {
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
                QuickHudPanel.yieldHud(player);
                player.sendOverlayMessage(Component.literal(text));
            }
        }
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
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            UUID id = handler.player.getUUID();
            ServerPlayer current = server.getPlayerList().getPlayer(id);
            if (current == null || current == handler.player) {
                LAST_NOTICE.remove(id);
            }
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> LAST_NOTICE.clear());
    }
}
