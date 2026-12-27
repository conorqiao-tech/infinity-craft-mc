package dev.convergence;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.DamageTypeTags;
import net.minecraft.util.Mth;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.EntityReference;
import net.minecraft.world.entity.Leashable;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.animal.feline.Cat;
import net.minecraft.world.entity.animal.parrot.Parrot;
import net.minecraft.world.entity.animal.wolf.Wolf;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Server-side Vanilla+ tamed companion recall whistle, sit/stand controls, and friendly-fire
 * protection toggle. Purely server-side (zero mixins, zero chunk loading, zero invulnerability
 * flags) with strict mode-keyed NBT persistence and a Bedrock-friendly 27-slot ChestMenu.
 */
final class PetRecallWhistle {
    static final String STATE_KEY = "pet_recall_whistle_v1";
    static final int FORMAT_VERSION = 1;
    static final String FRIEND_TAG = "convergence_friend";
    static final String AGENT_TAG = AgentCompanions.TAG;
    static final long RECALL_COOLDOWN_TICKS = 100L;
    static final int MAX_RECALL_PER_USE = 16;
    static final int MAX_LANDING_OCCUPANCY = 2;
    static final double ALREADY_NEAR_DIST_SQR = 6.25;
    static final int MAX_LIST_ENTRIES = 12;
    static final int MAX_OVERLAY_CODE_POINTS = 120;
    static long saveCount;

    static final int MENU_SIZE = 27;
    static final int MENU_SLOT_RECALL = 10;
    static final int MENU_SLOT_PROTECT = 12;
    static final int MENU_SLOT_SIT = 14;
    static final int MENU_SLOT_STAND = 15;
    static final int MENU_SLOT_LIST = 16;
    static final int MENU_SLOT_CLOSE = 22;

    static final long REFUSAL_COOLDOWN_TICKS = 20L;
    static final long MENU_TOGGLE_DEBOUNCE_TICKS = 10L;
    private static final int MAX_REFUSAL_TRACKED = 512;
    private static final int[] LANDING_DY_ORDER = {0, 1, -1, 2};
    private static final int MAX_LANDING_RADIUS = 3;
    private static final int MAX_PET_NAME_CODE_POINTS = 28;

    private static final Settings DEFAULT_SETTINGS = new Settings(false, -1L);
    private static final Map<UUID, RefusalStamp> LAST_REFUSAL = new LinkedHashMap<>();
    private static final Map<UUID, RefusalStamp> LAST_MENU_TOGGLE = new LinkedHashMap<>();

    record Settings(boolean protect, long lastRecallTick) {}
    private record RefusalStamp(MinecraftServer server, long tick) {}
    private record PlannedMove(TamableAnimal pet, BlockPos landing) {}
    private record LandingAttempt(BlockPos landing, boolean spawnProtected) {}
    private record CompanionScan(List<TamableAnimal> loaded, int notLoaded) {}

    private PetRecallWhistle() {}

    static void register() {
        ServerLivingEntityEvents.ALLOW_DAMAGE.register(PetRecallWhistle::allowDamage);
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            ServerPlayer active = server.getPlayerList().getPlayer(handler.player.getUUID());
            if (active == null || active == handler.player) {
                LAST_REFUSAL.remove(handler.player.getUUID());
                LAST_MENU_TOGGLE.remove(handler.player.getUUID());
            }
        });
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            LAST_REFUSAL.clear();
            LAST_MENU_TOGGLE.clear();
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            LAST_REFUSAL.clear();
            LAST_MENU_TOGGLE.clear();
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            LAST_REFUSAL.clear();
            LAST_MENU_TOGGLE.clear();
        });
        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> dispatcher.register(
            Commands.literal("pet")
                .executes(ctx -> openMenu(ctx.getSource().getPlayerOrException()))
                .then(Commands.literal("help")
                    .executes(ctx -> showHelp(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("menu")
                    .executes(ctx -> openMenu(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("status")
                    .executes(ctx -> showStatus(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("recall")
                    .executes(ctx -> recall(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("list")
                    .executes(ctx -> listPets(ctx.getSource().getPlayerOrException(), 1))
                    .then(Commands.argument("page", IntegerArgumentType.integer(1))
                        .executes(ctx -> listPets(
                            ctx.getSource().getPlayerOrException(),
                            IntegerArgumentType.getInteger(ctx, "page")
                        ))))
                .then(Commands.literal("sit")
                    .executes(ctx -> setSitting(ctx.getSource().getPlayerOrException(), true)))
                .then(Commands.literal("stand")
                    .executes(ctx -> setSitting(ctx.getSource().getPlayerOrException(), false)))
                .then(Commands.literal("protect")
                    .executes(ctx -> showProtectStatus(ctx.getSource().getPlayerOrException()))
                    .then(Commands.literal("on")
                        .executes(ctx -> setProtect(ctx.getSource().getPlayerOrException(), true)))
                    .then(Commands.literal("off")
                        .executes(ctx -> setProtect(ctx.getSource().getPlayerOrException(), false)))
                    .then(Commands.literal("toggle")
                        .executes(ctx -> toggleProtect(ctx.getSource().getPlayerOrException())))
                    .then(Commands.literal("status")
                        .executes(ctx -> showProtectStatus(ctx.getSource().getPlayerOrException()))))));
    }

    // ---- Identity, mode, and screen guards ----------------------------------------------------

    static boolean isCurrentPlayer(ServerPlayer p) {
        return p != null && !p.isRemoved() && !p.hasDisconnected() && p.connection != null
            && p.connection.isAcceptingMessages()
            && p.level() != null
            && p.level().getServer() != null
            && p.level().getServer().getPlayerList().getPlayer(p.getUUID()) == p;
    }

    static GameModes.Mode safeMode(ServerPlayer p) {
        if (p == null) return null;
        try {
            CompoundTag st = GameModes.state(p);
            if (st.contains("active") && !(st.get("active") instanceof StringTag)) {
                return null;
            }
            return GameModes.current(p);
        } catch (IllegalStateException badMode) {
            return null;
        }
    }

    private static boolean isAllowedMode(GameModes.Mode mode) {
        return mode == GameModes.Mode.SURVIVAL
            || mode == GameModes.Mode.HARDCORE
            || mode == GameModes.Mode.CREATIVE;
    }

    private static boolean isAllowedModeName(String name) {
        return "SURVIVAL".equals(name) || "HARDCORE".equals(name) || "CREATIVE".equals(name);
    }

    static boolean isRecognizedWorldForMode(ServerLevel level, GameModes.Mode mode) {
        if (level == null || mode == null) return false;
        return switch (mode) {
            case SURVIVAL -> level.dimension().equals(Level.OVERWORLD)
                || level.dimension().equals(Level.NETHER)
                || level.dimension().equals(Level.END);
            case HARDCORE -> "convergence:hardcore".equals(level.dimension().identifier().toString());
            case CREATIVE -> "convergence:creative".equals(level.dimension().identifier().toString());
            default -> false;
        };
    }

    private static boolean hasExactGameType(ServerPlayer p, GameModes.Mode mode) {
        GameType gt = p.gameMode.getGameModeForPlayer();
        return ((mode == GameModes.Mode.SURVIVAL || mode == GameModes.Mode.HARDCORE) && gt == GameType.SURVIVAL)
            || (mode == GameModes.Mode.CREATIVE && gt == GameType.CREATIVE);
    }

    static boolean canUse(ServerPlayer p, boolean requireEmptyScreen) {
        if (!isCurrentPlayer(p) || !ServerMenu.allowed(p) || !p.isAlive()
            || p.isSpectator() || p.isSleeping()) {
            return false;
        }
        GameModes.Mode mode = safeMode(p);
        if (mode == null || !isAllowedMode(mode) || !isRecognizedWorldForMode(p.level(), mode)
            || mode != GameModes.of(p.level())) {
            return false;
        }
        if (!hasExactGameType(p, mode)) {
            return false;
        }
        return !requireEmptyScreen || InfinityJourney.emptyScreen(p);
    }

    private static boolean canUseWithMenu(ServerPlayer p, boolean requireScreenGuard, boolean allowOwnMenu) {
        if (!canUse(p, false)) return false;
        if (!requireScreenGuard) return true;
        if (allowOwnMenu && p.containerMenu instanceof PetRecallMenu menu
            && menu.isOwnedBy(p) && menu.getCarried().isEmpty()) {
            return true;
        }
        return InfinityJourney.emptyScreen(p);
    }

    static long currentClock(ServerPlayer p) {
        if (p == null || p.level() == null || p.level().getServer() == null) return -1L;
        ServerLevel overworld = p.level().getServer().overworld();
        return overworld == null ? -1L : overworld.getGameTime();
    }

    // ---- Text sanitization & rate-limited notifications ---------------------------------------

    /**
     * Strips Minecraft formatting pairs (§.), stray §, ISO controls, Unicode FORMAT code points,
     * and Bedrock controller Private Use Area code points (U+E000..U+F8FF).
     */
    static String sanitize(String input) {
        if (input == null || input.isEmpty()) return "";
        var out = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); ) {
            int cp = input.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == '§') {
                if (i < input.length()) {
                    int next = input.codePointAt(i);
                    i += Character.charCount(next);
                }
                continue;
            }
            if (Character.isISOControl(cp)
                || Character.getType(cp) == Character.FORMAT
                || (cp >= 0xE000 && cp <= 0xF8FF)) {
                continue;
            }
            out.appendCodePoint(cp);
        }
        return out.toString();
    }

    private static String truncateCodePoints(String clean, int maxCodePoints) {
        int count = clean.codePointCount(0, clean.length());
        if (count <= maxCodePoints) return clean;
        return clean.substring(0, clean.offsetByCodePoints(0, maxCodePoints));
    }

    static String capOverlay(String input) {
        return truncateCodePoints(sanitize(input), MAX_OVERLAY_CODE_POINTS);
    }

    private static void notifyPlayer(ServerPlayer p, String message) {
        if (!isCurrentPlayer(p) || p.isSpectator()) return;
        String clean = capOverlay(message);
        CommunityServer.say(p, clean);
        if (!(p.containerMenu instanceof PetRecallMenu)) {
            QuickHudPanel.yieldHud(p);
            p.sendOverlayMessage(Component.literal(clean));
        }
    }

    private static void notifyRefusal(ServerPlayer p, String message) {
        if (!isCurrentPlayer(p) || p.isSpectator()) return;
        MinecraftServer server = p.level().getServer();
        long now = currentClock(p);
        UUID id = p.getUUID();
        if (server != null && now >= 0L) {
            RefusalStamp last = LAST_REFUSAL.get(id);
            if (last != null && last.server() == server && last.tick() >= 0L
                && last.tick() <= now && (now - last.tick()) < REFUSAL_COOLDOWN_TICKS) {
                return;
            }
            pruneStampMap(LAST_REFUSAL, server, now, REFUSAL_COOLDOWN_TICKS);
            LAST_REFUSAL.put(id, new RefusalStamp(server, now));
        }
        notifyPlayer(p, message);
    }

    private static void pruneStampMap(
        Map<UUID, RefusalStamp> map,
        MinecraftServer server,
        long now,
        long windowTicks
    ) {
        if (map.size() < MAX_REFUSAL_TRACKED) return;
        Iterator<Map.Entry<UUID, RefusalStamp>> it = map.entrySet().iterator();
        while (it.hasNext() && map.size() >= MAX_REFUSAL_TRACKED) {
            RefusalStamp stamp = it.next().getValue();
            if (stamp == null || stamp.server() != server || stamp.tick() < 0L
                || stamp.tick() > now || (now - stamp.tick()) >= windowTicks) {
                it.remove();
            }
        }
        while (map.size() >= MAX_REFUSAL_TRACKED) {
            Iterator<UUID> first = map.keySet().iterator();
            if (!first.hasNext()) break;
            first.next();
            first.remove();
        }
    }

    private static boolean canRunMenuToggle(ServerPlayer p) {
        if (!isCurrentPlayer(p)) return false;
        MinecraftServer server = p.level().getServer();
        long now = currentClock(p);
        if (server == null || now < 0L) return true;
        UUID id = p.getUUID();
        RefusalStamp last = LAST_MENU_TOGGLE.get(id);
        if (last != null && last.server() == server && last.tick() >= 0L
            && last.tick() <= now && (now - last.tick()) < MENU_TOGGLE_DEBOUNCE_TICKS) {
            return false;
        }
        pruneStampMap(LAST_MENU_TOGGLE, server, now, MENU_TOGGLE_DEBOUNCE_TICKS);
        LAST_MENU_TOGGLE.put(id, new RefusalStamp(server, now));
        return true;
    }

    private static void refuseUse(ServerPlayer p, boolean requireScreenGuard) {
        if (!isCurrentPlayer(p) || p.isSpectator()) return;
        if (!p.isAlive()) {
            notifyRefusal(p, "Pet Whistle unavailable while dead.");
        } else if (p.isSleeping()) {
            notifyRefusal(p, "Pet Whistle unavailable while sleeping.");
        } else if (!ServerMenu.allowed(p)) {
            notifyRefusal(p, "Pet Whistle unavailable right now.");
        } else {
            GameModes.Mode mode = safeMode(p);
            if (mode == null || !isAllowedMode(mode) || !isRecognizedWorldForMode(p.level(), mode)
                || mode != GameModes.of(p.level()) || !hasExactGameType(p, mode)) {
                notifyRefusal(p, "Pet Whistle requires Survival, Hardcore, or Creative.");
            } else if (requireScreenGuard && !InfinityJourney.emptyScreen(p)) {
                notifyRefusal(p, "Close your open screen before using Pet Whistle.");
            } else {
                notifyRefusal(p, "Pet Whistle unavailable right now.");
            }
        }
    }

    // ---- Strict mode-keyed NBT persistence ----------------------------------------------------

    private static boolean validProtectTag(CompoundTag tag) {
        if (!tag.contains("protect")) return true;
        if (!(tag.get("protect") instanceof ByteTag)) return false;
        byte raw = tag.getByteOr("protect", (byte) -1);
        return raw == 0 || raw == 1;
    }

    private static boolean validCooldownTag(CompoundTag tag) {
        if (!tag.contains("last_recall_tick")) return true;
        return tag.get("last_recall_tick") instanceof LongTag;
    }

    /**
     * Strictly validates format = 1 and mode-keyed field types. Unknown, future-format, or
     * malformed compounds fail closed and are never modified or overwritten.
     */
    static boolean writable(ServerPlayer p) {
        if (p == null) return false;
        var root = GameModes.state(p);
        if (!root.contains(STATE_KEY)) return true;
        if (!(root.get(STATE_KEY) instanceof CompoundTag saved)) return false;
        for (String key : saved.keySet()) {
            if (!"format".equals(key) && !"modes".equals(key)) return false;
        }
        if (!(saved.get("format") instanceof IntTag) || saved.getIntOr("format", -1) != FORMAT_VERSION) {
            return false;
        }
        if (saved.contains("modes")) {
            if (!(saved.get("modes") instanceof CompoundTag modes)) return false;
            for (String modeKey : modes.keySet()) {
                if (!isAllowedModeName(modeKey)) return false;
                if (!(modes.get(modeKey) instanceof CompoundTag modeTag)) return false;
                for (String field : modeTag.keySet()) {
                    if (!"protect".equals(field) && !"last_recall_tick".equals(field)) return false;
                }
                if (!validProtectTag(modeTag) || !validCooldownTag(modeTag)) return false;
            }
        }
        return true;
    }

    static Settings settings(ServerPlayer p) {
        if (p == null) return DEFAULT_SETTINGS;
        GameModes.Mode mode = safeMode(p);
        if (mode == null || !isAllowedMode(mode)) return DEFAULT_SETTINGS;
        return settings(p, mode);
    }

    static Settings settings(ServerPlayer p, GameModes.Mode mode) {
        if (p == null || mode == null || !isAllowedMode(mode)) return DEFAULT_SETTINGS;
        if (!writable(p)) return DEFAULT_SETTINGS;
        var root = GameModes.state(p);
        if (!root.contains(STATE_KEY)) return DEFAULT_SETTINGS;
        var saved = root.getCompoundOrEmpty(STATE_KEY);
        if (!saved.contains("modes")) return DEFAULT_SETTINGS;
        var modes = saved.getCompoundOrEmpty("modes");
        if (!modes.contains(mode.name())) return DEFAULT_SETTINGS;
        var modeTag = modes.getCompoundOrEmpty(mode.name());
        boolean protect = modeTag.getBooleanOr("protect", false);
        long lastRecall = modeTag.contains("last_recall_tick")
            ? modeTag.getLongOr("last_recall_tick", -1L)
            : -1L;
        return new Settings(protect, lastRecall);
    }

    private static boolean saveSettings(
        ServerPlayer p,
        GameModes.Mode mode,
        boolean protect,
        long lastRecallTick,
        boolean writeCooldown
    ) {
        if (!isCurrentPlayer(p) || mode == null || !isAllowedMode(mode)) return false;
        if (!writable(p)) {
            notifyRefusal(p, "Pet Whistle settings need host review; saved data was preserved.");
            return false;
        }
        var root = GameModes.state(p);
        var saved = root.contains(STATE_KEY) ? root.getCompoundOrEmpty(STATE_KEY).copy() : new CompoundTag();
        saved.putInt("format", FORMAT_VERSION);
        var modes = saved.contains("modes") ? saved.getCompoundOrEmpty("modes").copy() : new CompoundTag();
        var modeTag = modes.contains(mode.name()) ? modes.getCompoundOrEmpty(mode.name()).copy() : new CompoundTag();
        modeTag.putBoolean("protect", protect);
        if (writeCooldown) {
            modeTag.putLong("last_recall_tick", lastRecallTick);
        }
        modes.put(mode.name(), modeTag);
        saved.put("modes", modes);
        root.put(STATE_KEY, saved);
        saveCount++;
        PlayerPersistence.save(p);
        return true;
    }

    // ---- Overflow-safe cooldown math ----------------------------------------------------------

    static long remainingCooldownTicks(long now, long lastRecallTick) {
        if (now < 0L || lastRecallTick < 0L || lastRecallTick > now) {
            return 0L;
        }
        long elapsed = now - lastRecallTick;
        return elapsed >= RECALL_COOLDOWN_TICKS ? 0L : (RECALL_COOLDOWN_TICKS - elapsed);
    }

    private static String formatSeconds(long ticks) {
        long seconds = Math.max(1L, (ticks + 19L) / 20L);
        return seconds + "s";
    }

    // ---- Companion filtering & shoulder parrot detection --------------------------------------

    static boolean isSupportedPetType(Entity e) {
        return e instanceof Wolf || e instanceof Cat || e instanceof Parrot;
    }

    static UUID ownerUuid(TamableAnimal pet) {
        if (pet == null) return null;
        EntityReference<LivingEntity> ref = pet.getOwnerReference();
        return ref == null ? null : ref.getUUID();
    }

    static boolean isExcludedEntity(Entity e) {
        if (e == null) return false;
        Set<String> tags = e.entityTags();
        return tags.contains(FRIEND_TAG) || tags.contains(AGENT_TAG);
    }

    static boolean isChunkAndEntitiesLoaded(ServerLevel level, int cx, int cz) {
        return level.getChunkSource().getChunkNow(cx, cz) != null
            && level.areEntitiesLoaded(ChunkPos.pack(cx, cz));
    }

    private static boolean isChunkAndEntitiesLoadedAt(ServerLevel level, BlockPos pos) {
        return isChunkAndEntitiesLoaded(level, pos.getX() >> 4, pos.getZ() >> 4);
    }

    private static boolean isOwnedCompanionEntity(ServerPlayer owner, Entity e) {
        if (owner == null || !isSupportedPetType(e)) return false;
        TamableAnimal pet = (TamableAnimal) e;
        if (!pet.isAlive() || pet.isRemoved() || pet.level() != owner.level()) return false;
        if (!pet.isTame() || isExcludedEntity(pet)) return false;
        return owner.getUUID().equals(ownerUuid(pet));
    }

    static boolean isOwnedCompanion(ServerPlayer owner, Entity e) {
        return isOwnedCompanionEntity(owner, e)
            && isChunkAndEntitiesLoadedAt(owner.level(), e.blockPosition());
    }

    static boolean isInSafeBounds(ServerLevel level, BlockPos pos) {
        if (level == null || pos == null) return false;
        int x = pos.getX();
        int y = pos.getY();
        int z = pos.getZ();
        return x >= -30_000_000 && x <= 29_999_999
            && z >= -30_000_000 && z <= 29_999_999
            && y >= -2048 && y <= 2047
            && level.isInWorldBounds(pos)
            && Level.isInSpawnableBounds(pos);
    }

    static boolean hasLeashRelationship(TamableAnimal pet) {
        return pet != null
            && (pet.isLeashed() || pet.getLeashData() != null || !Leashable.leashableLeashedTo(pet).isEmpty());
    }

    private static boolean isSpawnProtected(ServerPlayer owner, ServerLevel level, BlockPos pos) {
        return !level.mayInteract(owner, pos) || !owner.mayInteract(level, pos);
    }

    private static boolean isPetSpawnProtected(ServerPlayer owner, TamableAnimal pet) {
        if (owner == null || pet == null) return false;
        ServerLevel level = owner.level();
        BlockPos pos = pet.blockPosition();
        return isInSafeBounds(level, pos)
            && level.getWorldBorder().isWithinBounds(pos)
            && isChunkAndEntitiesLoadedAt(level, pos)
            && !isPortalBlock(level.getBlockState(pos))
            && isSpawnProtected(owner, level, pos);
    }

    static boolean isSafeToMove(ServerPlayer owner, TamableAnimal pet) {
        if (owner == null || pet == null) return false;
        if (hasLeashRelationship(pet)) return false;
        if (pet.isPassenger() || pet.isVehicle()) return false;
        ServerLevel level = owner.level();
        BlockPos pos = pet.blockPosition();
        return isInSafeBounds(level, pos)
            && level.getWorldBorder().isWithinBounds(pos)
            && isChunkAndEntitiesLoadedAt(level, pos)
            && !isPortalBlock(level.getBlockState(pos))
            && !isSpawnProtected(owner, level, pos);
    }

    private static boolean isParrotShoulderTag(CompoundTag tag) {
        if (tag == null || tag.isEmpty()) return false;
        String id = tag.getStringOr("id", "");
        return "minecraft:parrot".equals(id) || "parrot".equals(id);
    }

    static int countShoulderParrots(ServerPlayer p) {
        if (p == null) return 0;
        int count = 0;
        if (p.getShoulderParrotLeft().isPresent() || isParrotShoulderTag(p.getShoulderEntityLeft())) {
            count++;
        }
        if (p.getShoulderParrotRight().isPresent() || isParrotShoulderTag(p.getShoulderEntityRight())) {
            count++;
        }
        return count;
    }

    private static String speciesName(TamableAnimal pet) {
        if (pet instanceof Wolf) return "Wolf";
        if (pet instanceof Cat) return "Cat";
        if (pet instanceof Parrot) return "Parrot";
        return "Pet";
    }

    private static String safePetName(TamableAnimal pet) {
        if (pet.hasCustomName() && pet.getCustomName() != null) {
            String cleaned = truncateCodePoints(sanitize(pet.getCustomName().getString()), MAX_PET_NAME_CODE_POINTS).trim();
            if (!cleaned.isEmpty()) return cleaned;
        }
        return speciesName(pet);
    }

    private static CompanionScan scanOwnedCompanions(ServerPlayer owner) {
        List<TamableAnimal> loaded = new ArrayList<>();
        int notLoaded = 0;
        ServerLevel level = owner.level();
        for (Entity entity : level.getAllEntities()) {
            if (!isOwnedCompanionEntity(owner, entity)) continue;
            TamableAnimal pet = (TamableAnimal) entity;
            if (isChunkAndEntitiesLoadedAt(level, pet.blockPosition())) {
                loaded.add(pet);
            } else {
                notLoaded++;
            }
        }
        loaded.sort(Comparator.comparing(Entity::getUUID));
        return new CompanionScan(loaded, notLoaded);
    }

    // ---- Safe floor search (zero chunk loading) -----------------------------------------------

    private static boolean isPortalBlock(BlockState state) {
        return state.is(BlockTags.PORTALS)
            || state.is(Blocks.NETHER_PORTAL)
            || state.is(Blocks.END_PORTAL)
            || state.is(Blocks.END_GATEWAY);
    }

    private static boolean isHazardousBlock(BlockState state) {
        return isPortalBlock(state)
            || state.is(Blocks.MAGMA_BLOCK)
            || state.is(Blocks.CAMPFIRE)
            || state.is(Blocks.SOUL_CAMPFIRE)
            || state.is(Blocks.CACTUS)
            || state.is(Blocks.SWEET_BERRY_BUSH)
            || state.is(Blocks.WITHER_ROSE)
            || state.is(Blocks.FIRE)
            || state.is(Blocks.SOUL_FIRE)
            || state.is(Blocks.LAVA)
            || state.is(Blocks.POWDER_SNOW)
            || state.is(Blocks.POINTED_DRIPSTONE)
            || state.is(Blocks.COBWEB);
    }

    static boolean isSafeLandingSpot(ServerPlayer owner, ServerLevel level, TamableAnimal pet, BlockPos feet) {
        return checkLandingSpot(owner, level, pet, feet, null);
    }

    private static boolean checkLandingSpot(
        ServerPlayer owner,
        ServerLevel level,
        TamableAnimal pet,
        BlockPos feet,
        boolean[] sawSpawnProtected
    ) {
        if (owner == null || level == null || pet == null || feet == null) return false;
        if (feet.getY() <= level.getMinY()) return false;
        BlockPos below = feet.below();
        BlockPos head = feet.above();
        if (!isInSafeBounds(level, below) || !isInSafeBounds(level, feet) || !isInSafeBounds(level, head)) {
            return false;
        }

        AABB destBox = pet.getDimensions(pet.getPose()).makeBoundingBox(
            feet.getX() + 0.5,
            feet.getY(),
            feet.getZ() + 0.5
        );
        int minBx = Mth.floor(destBox.minX);
        int maxBx = Math.max(minBx, Mth.floor(destBox.maxX - 1.0E-6));
        int minBy = Mth.floor(destBox.minY);
        int maxBy = Math.max(minBy, Mth.floor(destBox.maxY - 1.0E-6));
        int minBz = Mth.floor(destBox.minZ);
        int maxBz = Math.max(minBz, Mth.floor(destBox.maxZ - 1.0E-6));
        int supportY = feet.getY() - 1;

        if (!isInSafeBounds(level, new BlockPos(minBx, supportY, minBz))
            || !isInSafeBounds(level, new BlockPos(maxBx, supportY, maxBz))
            || !isInSafeBounds(level, new BlockPos(minBx, minBy, minBz))
            || !isInSafeBounds(level, new BlockPos(maxBx, maxBy, maxBz))) {
            return false;
        }
        if (!level.getWorldBorder().isWithinBounds(feet) || !level.getWorldBorder().isWithinBounds(destBox)) {
            return false;
        }

        // Preflight ALL chunks (with ±1 block halo for tall shapes) and entity storage before ANY state/collision lookup.
        int minBlockCx = (Mth.floor(destBox.minX - 1.0E-7) - 1) >> 4;
        int maxBlockCx = (Mth.floor(destBox.maxX + 1.0E-7) + 1) >> 4;
        int minBlockCz = (Mth.floor(destBox.minZ - 1.0E-7) - 1) >> 4;
        int maxBlockCz = (Mth.floor(destBox.maxZ + 1.0E-7) + 1) >> 4;
        for (int cx = minBlockCx; cx <= maxBlockCx; cx++) {
            for (int cz = minBlockCz; cz <= maxBlockCz; cz++) {
                if (level.getChunkSource().getChunkNow(cx, cz) == null) return false;
            }
        }
        int minEntCx = SectionPos.posToSectionCoord(destBox.minX - 2.0 - 1.0E-7);
        int maxEntCx = SectionPos.posToSectionCoord(destBox.maxX + 2.0 + 1.0E-7);
        int minEntCz = SectionPos.posToSectionCoord(destBox.minZ - 2.0 - 1.0E-7);
        int maxEntCz = SectionPos.posToSectionCoord(destBox.maxZ + 2.0 + 1.0E-7);
        for (int cx = minEntCx; cx <= maxEntCx; cx++) {
            for (int cz = minEntCz; cz <= maxEntCz; cz++) {
                if (!level.areEntitiesLoaded(ChunkPos.pack(cx, cz))) return false;
            }
        }

        if (isSpawnProtected(owner, level, feet)) {
            if (sawSpawnProtected != null) sawSpawnProtected[0] = true;
            return false;
        }

        for (BlockPos supportPos : BlockPos.betweenClosed(minBx, supportY, minBz, maxBx, supportY, maxBz)) {
            if (isSpawnProtected(owner, level, supportPos)) {
                if (sawSpawnProtected != null) sawSpawnProtected[0] = true;
                return false;
            }
            BlockState belowState = level.getBlockState(supportPos);
            if (!belowState.isFaceSturdy(level, supportPos, Direction.UP)
                || !belowState.getFluidState().isEmpty()
                || isHazardousBlock(belowState)) {
                return false;
            }
        }

        BlockState feetState = level.getBlockState(feet);
        if (!feetState.getFluidState().isEmpty()
            || !feetState.getCollisionShape(level, feet).isEmpty()
            || isHazardousBlock(feetState)) {
            return false;
        }

        BlockState headState = level.getBlockState(head);
        if (!headState.getFluidState().isEmpty()
            || !headState.getCollisionShape(level, head).isEmpty()
            || isHazardousBlock(headState)) {
            return false;
        }

        for (BlockPos bodyPos : BlockPos.betweenClosed(minBx, minBy, minBz, maxBx, maxBy, maxBz)) {
            BlockState bodyState = level.getBlockState(bodyPos);
            if (!bodyState.getFluidState().isEmpty()
                || !bodyState.getCollisionShape(level, bodyPos).isEmpty()
                || isHazardousBlock(bodyState)) {
                return false;
            }
        }

        if (!level.noCollision(pet, destBox)) return false;
        int nearbyLiving = level.getEntitiesOfClass(
            LivingEntity.class,
            destBox.inflate(0.25),
            e -> e != pet && e != owner && e.isAlive() && !e.isRemoved()
        ).size();
        return nearbyLiving < MAX_LANDING_OCCUPANCY;
    }

    private static boolean hasOverlap(List<AABB> boxes, AABB target) {
        for (AABB box : boxes) {
            if (box.intersects(target)) return true;
        }
        return false;
    }

    static BlockPos findSafeLanding(ServerPlayer owner, TamableAnimal pet, Set<BlockPos> reserved) {
        return findSafeLandingAttempt(owner, pet, reserved, List.of()).landing();
    }

    private static LandingAttempt findSafeLandingAttempt(
        ServerPlayer owner,
        TamableAnimal pet,
        Set<BlockPos> reserved,
        List<AABB> reservedBoxes
    ) {
        ServerLevel level = owner.level();
        BlockPos origin = owner.blockPosition();
        EntityDimensions dims = pet.getDimensions(pet.getPose());
        boolean[] sawSpawnProtected = new boolean[1];
        for (int dy : LANDING_DY_ORDER) {
            for (int r = 1; r <= MAX_LANDING_RADIUS; r++) {
                for (int dx = -r; dx <= r; dx++) {
                    for (int dz = -r; dz <= r; dz++) {
                        if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                        BlockPos candidate = origin.offset(dx, dy, dz);
                        if (reserved != null && reserved.contains(candidate)) continue;
                        AABB destBox = dims.makeBoundingBox(
                            candidate.getX() + 0.5,
                            candidate.getY(),
                            candidate.getZ() + 0.5
                        );
                        if (reservedBoxes != null && hasOverlap(reservedBoxes, destBox)) continue;
                        if (checkLandingSpot(owner, level, pet, candidate, sawSpawnProtected)) {
                            return new LandingAttempt(candidate, false);
                        }
                    }
                }
            }
        }
        return new LandingAttempt(null, sawSpawnProtected[0]);
    }

    // ---- Commands & menu-backed actions -------------------------------------------------------

    static int showHelp(ServerPlayer p) {
        if (!isCurrentPlayer(p) || p.isSpectator()) return 0;
        notifyPlayer(p, "/pet menu · status · recall · list [page] · sit · stand · protect on/off/toggle/status");
        return 1;
    }

    static int showStatus(ServerPlayer p) {
        if (!isCurrentPlayer(p) || p.isSpectator()) return 0;
        if (!canUse(p, false)) {
            refuseUse(p, false);
            return 0;
        }
        GameModes.Mode mode = safeMode(p);
        String protectText = !writable(p) ? "LOCKED" : (settings(p, mode).protect() ? "ON" : "OFF");
        CompanionScan scan = scanOwnedCompanions(p);
        int sitting = 0;
        int leashed = 0;
        int riding = 0;
        for (TamableAnimal pet : scan.loaded()) {
            if (pet.isOrderedToSit()) sitting++;
            if (hasLeashRelationship(pet)) leashed++;
            if (pet.isPassenger() || pet.isVehicle()) riding++;
        }
        int shoulder = countShoulderParrots(p);
        String summary = formatBreakdown(
            "Pet status",
            mode.name() + " · protect=" + protectText + " · " + scan.loaded().size() + " loaded",
            sitting,
            leashed,
            riding,
            0,
            0,
            0,
            shoulder,
            scan.notLoaded(),
            0,
            null
        );
        notifyPlayer(p, summary);
        return 1;
    }

    static int showProtectStatus(ServerPlayer p) {
        if (!isCurrentPlayer(p) || p.isSpectator()) return 0;
        if (!ServerMenu.allowed(p)) {
            notifyRefusal(p, "Pet Whistle unavailable right now.");
            return 0;
        }
        GameModes.Mode mode = safeMode(p);
        if (mode == null || !isAllowedMode(mode) || !isRecognizedWorldForMode(p.level(), mode)
            || mode != GameModes.of(p.level()) || !hasExactGameType(p, mode)) {
            notifyRefusal(p, "Pet protect status requires Survival, Hardcore, or Creative.");
            return 0;
        }
        if (!writable(p)) {
            notifyPlayer(p, "Pet protect: LOCKED · saved data preserved");
            return 1;
        }
        Settings cfg = settings(p, mode);
        notifyPlayer(p, "Pet protect: " + (cfg.protect() ? "ON" : "OFF") + " · " + mode.name());
        return 1;
    }

    static int setProtect(ServerPlayer p, boolean protect) {
        return setProtectInternal(p, protect, false);
    }

    static int toggleProtect(ServerPlayer p) {
        return toggleProtectInternal(p, false);
    }

    private static int toggleProtectInternal(ServerPlayer p, boolean allowOwnMenu) {
        if (!isCurrentPlayer(p) || p.isSpectator()) return 0;
        if (!canUseWithMenu(p, true, allowOwnMenu)) {
            refuseUse(p, !allowOwnMenu);
            return 0;
        }
        if (!writable(p)) {
            notifyRefusal(p, "Pet Whistle settings need host review; saved data was preserved.");
            return 0;
        }
        GameModes.Mode mode = safeMode(p);
        Settings current = settings(p, mode);
        return setProtectInternal(p, !current.protect(), allowOwnMenu);
    }

    private static int setProtectInternal(ServerPlayer p, boolean protect, boolean allowOwnMenu) {
        if (!isCurrentPlayer(p) || p.isSpectator()) return 0;
        if (!canUseWithMenu(p, true, allowOwnMenu)) {
            refuseUse(p, !allowOwnMenu);
            return 0;
        }
        if (!writable(p)) {
            notifyRefusal(p, "Pet Whistle settings need host review; saved data was preserved.");
            return 0;
        }
        GameModes.Mode mode = safeMode(p);
        Settings current = settings(p, mode);
        if (current.protect() == protect) {
            notifyPlayer(p, "Pet protect: " + (protect ? "ON" : "OFF") + " · already " + (protect ? "ON" : "OFF"));
            return 1;
        }
        if (!saveSettings(p, mode, protect, current.lastRecallTick(), false)) {
            return 0;
        }
        notifyPlayer(p, "Pet protect: " + (protect ? "ON" : "OFF") + " · " + mode.name());
        return 1;
    }

    static int recall(ServerPlayer p) {
        return recallInternal(p, false);
    }

    private static int recallInternal(ServerPlayer p, boolean allowOwnMenu) {
        if (!isCurrentPlayer(p) || p.isSpectator()) return 0;
        if (!canUseWithMenu(p, true, allowOwnMenu)) {
            refuseUse(p, !allowOwnMenu);
            return 0;
        }
        if (!writable(p)) {
            notifyRefusal(p, "Pet Whistle settings need host review; saved data was preserved.");
            return 0;
        }
        GameModes.Mode mode = safeMode(p);
        Settings current = settings(p, mode);
        long now = currentClock(p);
        long remaining = remainingCooldownTicks(now, current.lastRecallTick());
        if (remaining > 0L) {
            notifyRefusal(p, "Pet recall cooldown: " + formatSeconds(remaining));
            return 0;
        }

        ServerLevel level = p.level();
        CompanionScan scan = scanOwnedCompanions(p);
        List<TamableAnimal> pets = scan.loaded();
        int notLoaded = scan.notLoaded();
        int shoulder = countShoulderParrots(p);
        if (pets.isEmpty() && notLoaded == 0) {
            String msg = shoulder > 0
                ? "Pet recall: 0 recalled · " + shoulder + " on shoulder · Pets in unloaded areas can't be recalled"
                : "Pet recall: 0 recalled · Pets in unloaded areas can't be recalled";
            notifyPlayer(p, msg);
            return 0;
        }

        pets.sort((a, b) -> {
            int byDist = Double.compare(b.distanceToSqr(p), a.distanceToSqr(p));
            return byDist != 0 ? byDist : a.getUUID().compareTo(b.getUUID());
        });

        int sitting = 0;
        int leashed = 0;
        int riding = 0;
        int alreadyNear = 0;
        int spawnProtected = 0;
        int unsafe = 0;
        int capped = 0;
        Set<BlockPos> reserved = new HashSet<>();
        List<AABB> reservedBoxes = new ArrayList<>();
        Map<EntityDimensions, Boolean> failedDims = new HashMap<>();
        List<PlannedMove> plan = new ArrayList<>();

        for (TamableAnimal pet : pets) {
            if (pet.isOrderedToSit()) {
                sitting++;
                continue;
            }
            if (hasLeashRelationship(pet)) {
                leashed++;
                continue;
            }
            if (pet.isPassenger() || pet.isVehicle()) {
                riding++;
                continue;
            }
            if (!isSafeToMove(p, pet)) {
                if (isPetSpawnProtected(p, pet)) {
                    spawnProtected++;
                } else {
                    unsafe++;
                }
                continue;
            }
            if (pet.distanceToSqr(p) <= ALREADY_NEAR_DIST_SQR && Math.abs(pet.getY() - p.getY()) <= 1.5) {
                alreadyNear++;
                continue;
            }
            if (plan.size() >= MAX_RECALL_PER_USE) {
                capped++;
                continue;
            }
            EntityDimensions dims = pet.getDimensions(pet.getPose());
            Boolean cachedSpawnProtected = failedDims.get(dims);
            if (cachedSpawnProtected != null) {
                if (cachedSpawnProtected) {
                    spawnProtected++;
                } else {
                    unsafe++;
                }
                continue;
            }
            LandingAttempt attempt = findSafeLandingAttempt(p, pet, reserved, reservedBoxes);
            if (attempt.landing() == null) {
                failedDims.put(dims, attempt.spawnProtected());
                if (attempt.spawnProtected()) {
                    spawnProtected++;
                } else {
                    unsafe++;
                }
                continue;
            }
            BlockPos landing = attempt.landing();
            reserved.add(landing);
            reservedBoxes.add(dims.makeBoundingBox(landing.getX() + 0.5, landing.getY(), landing.getZ() + 0.5));
            plan.add(new PlannedMove(pet, landing));
        }

        int recalled = 0;
        if (!plan.isEmpty()) {
            if (now < 0L || !saveSettings(p, mode, current.protect(), now, true)) {
                if (now < 0L) {
                    notifyRefusal(p, "Pet recall unavailable right now.");
                }
                return 0;
            }

            for (PlannedMove move : plan) {
                TamableAnimal pet = move.pet();
                BlockPos landing = move.landing();
                if (level.getEntity(pet.getUUID()) != pet || !isOwnedCompanionEntity(p, pet)) {
                    unsafe++;
                    continue;
                }
                boolean moved = pet.teleportTo(
                    level,
                    landing.getX() + 0.5,
                    landing.getY(),
                    landing.getZ() + 0.5,
                    Set.of(),
                    pet.getYRot(),
                    pet.getXRot(),
                    false
                );
                if (moved) {
                    pet.setOrderedToSit(false);
                    pet.setInSittingPose(false);
                    pet.getNavigation().stop();
                    pet.setTarget(null);
                    if (pet instanceof Wolf wolf) {
                        wolf.stopBeingAngry();
                    }
                    pet.resetFallDistance();
                    pet.setDeltaMovement(Vec3.ZERO);
                    recalled++;
                    level.sendParticles(
                        ParticleTypes.HAPPY_VILLAGER,
                        landing.getX() + 0.5,
                        landing.getY() + 0.6,
                        landing.getZ() + 0.5,
                        3,
                        0.25,
                        0.25,
                        0.25,
                        0.02
                    );
                } else {
                    unsafe++;
                }
            }

            if (recalled > 0) {
                level.playSound(
                    null,
                    p.getX(),
                    p.getY(),
                    p.getZ(),
                    SoundEvents.AMETHYST_BLOCK_CHIME,
                    SoundSource.PLAYERS,
                    0.7f,
                    1.2f
                );
            }
        }

        String summary = formatBreakdown("Pet recall", recalled + " recalled", sitting, leashed, riding, spawnProtected, unsafe, capped, shoulder, notLoaded, alreadyNear, "already here");
        if (recalled == 0 && notLoaded == 0) {
            summary += " · Pets in unloaded areas can't be recalled";
        }
        notifyPlayer(p, summary);
        return recalled > 0 ? 1 : 0;
    }

    static int setSitting(ServerPlayer p, boolean sit) {
        return setSittingInternal(p, sit, false);
    }

    private static int setSittingInternal(ServerPlayer p, boolean sit, boolean allowOwnMenu) {
        if (!isCurrentPlayer(p) || p.isSpectator()) return 0;
        if (!canUseWithMenu(p, true, allowOwnMenu)) {
            refuseUse(p, !allowOwnMenu);
            return 0;
        }
        if (!writable(p)) {
            notifyRefusal(p, "Pet Whistle settings need host review; saved data was preserved.");
            return 0;
        }

        CompanionScan scan = scanOwnedCompanions(p);
        List<TamableAnimal> pets = scan.loaded();
        int notLoaded = scan.notLoaded();
        int shoulder = countShoulderParrots(p);
        int changed = 0;
        int already = 0;
        int leashed = 0;
        int riding = 0;
        int spawnProtected = 0;
        int unsafe = 0;

        for (TamableAnimal pet : pets) {
            if (hasLeashRelationship(pet)) {
                leashed++;
                continue;
            }
            if (pet.isPassenger() || pet.isVehicle()) {
                riding++;
                continue;
            }
            if (!isSafeToMove(p, pet)) {
                if (isPetSpawnProtected(p, pet)) {
                    spawnProtected++;
                } else {
                    unsafe++;
                }
                continue;
            }
            if (pet.isOrderedToSit() == sit) {
                already++;
                continue;
            }
            if (sit) {
                pet.getNavigation().stop();
                pet.setTarget(null);
            }
            pet.setOrderedToSit(sit);
            pet.setInSittingPose(sit);
            changed++;
        }

        String verb = sit ? "Pet sit" : "Pet stand";
        String doneLabel = changed + (sit ? " seated" : " standing");
        String alreadyLabel = sit ? "already sitting" : "already standing";
        String summary = formatBreakdown(verb, doneLabel, 0, leashed, riding, spawnProtected, unsafe, 0, shoulder, notLoaded, already, alreadyLabel);
        notifyPlayer(p, summary);
        return changed > 0 ? 1 : 0;
    }

    static int listPets(ServerPlayer p) {
        return listPets(p, 1);
    }

    static int listPets(ServerPlayer p, int page) {
        return listPetsInternal(p, page, false);
    }

    private static int listPetsInternal(ServerPlayer p, int requestedPage, boolean allowOwnMenu) {
        if (!isCurrentPlayer(p) || p.isSpectator()) return 0;
        if (!canUseWithMenu(p, false, allowOwnMenu)) {
            refuseUse(p, false);
            return 0;
        }

        CompanionScan scan = scanOwnedCompanions(p);
        List<TamableAnimal> pets = scan.loaded();
        int notLoaded = scan.notLoaded();
        int shoulder = countShoulderParrots(p);
        if (pets.isEmpty() && shoulder == 0 && notLoaded == 0) {
            notifyPlayer(p, "Pets: none loaded in this world");
            return 1;
        }

        int sitting = 0;
        int leashed = 0;
        int riding = 0;
        for (TamableAnimal pet : pets) {
            if (pet.isOrderedToSit()) sitting++;
            if (hasLeashRelationship(pet)) leashed++;
            if (pet.isPassenger() || pet.isVehicle()) riding++;
        }

        String header = formatBreakdown("Pets", pets.size() + " loaded", sitting, leashed, riding, 0, 0, 0, shoulder, notLoaded, 0, null);
        notifyPlayer(p, header);

        if (!pets.isEmpty()) {
            int totalPages = Math.max(1, (pets.size() + MAX_LIST_ENTRIES - 1) / MAX_LIST_ENTRIES);
            int page = Math.max(1, Math.min(requestedPage, totalPages));
            int start = (page - 1) * MAX_LIST_ENTRIES;
            int end = Math.min(pets.size(), start + MAX_LIST_ENTRIES);
            for (int i = start; i < end; i++) {
                TamableAnimal pet = pets.get(i);
                String state = pet.isOrderedToSit() ? "sitting" : "standing";
                if (hasLeashRelationship(pet)) state += ",leashed";
                if (pet.isPassenger() || pet.isVehicle()) state += ",riding";
                long dist = Math.round(Math.sqrt(pet.distanceToSqr(p)));
                String line = safePetName(pet) + " · " + speciesName(pet) + " · " + state + " · " + dist + "m";
                CommunityServer.say(p, capOverlay(line));
            }
            String pageLine = "Page " + page + "/" + totalPages;
            if (page < totalPages) {
                pageLine += " · /pet list " + (page + 1);
            }
            CommunityServer.say(p, "Pets: " + pageLine);
        }
        return 1;
    }

    private static String formatBreakdown(
        String prefix,
        String primary,
        int sitting,
        int leashed,
        int riding,
        int spawnProtected,
        int unsafe,
        int capped,
        int shoulder,
        int notLoaded,
        int already,
        String alreadyLabel
    ) {
        var sb = new StringBuilder(prefix).append(": ").append(primary);
        if (already > 0 && alreadyLabel != null) {
            sb.append(" · ").append(already).append(' ').append(alreadyLabel);
        }
        if (sitting > 0) sb.append(" · ").append(sitting).append(" sitting");
        if (leashed > 0) sb.append(" · ").append(leashed).append(" leashed");
        if (riding > 0) sb.append(" · ").append(riding).append(" riding");
        if (spawnProtected > 0) sb.append(" · ").append(spawnProtected).append(" spawn protected");
        if (unsafe > 0) sb.append(" · ").append(unsafe).append(" unsafe");
        if (capped > 0) sb.append(" · ").append(capped).append(" capped");
        if (shoulder > 0) sb.append(" · ").append(shoulder).append(" on shoulder");
        if (notLoaded > 0) sb.append(" · ").append(notLoaded).append(" not loaded");
        return sb.toString();
    }

    // ---- Friendly-fire protection (damage event only; never setInvulnerable) ------------------

    private static ServerPlayer resolveAttacker(DamageSource source) {
        if (source.getEntity() instanceof ServerPlayer sp) return sp;
        if (source.getDirectEntity() instanceof ServerPlayer sp) return sp;
        return null;
    }

    static boolean allowDamage(LivingEntity entity, DamageSource source, float amount) {
        if (source == null || source.is(DamageTypeTags.BYPASSES_INVULNERABILITY)) {
            return true;
        }
        if (!source.is(DamageTypeTags.IS_PLAYER_ATTACK) && !source.is(DamageTypeTags.IS_PROJECTILE)) {
            return true;
        }
        if (!(entity instanceof TamableAnimal pet) || !isSupportedPetType(pet)
            || !pet.isAlive() || pet.isRemoved() || !pet.isTame() || isExcludedEntity(pet)) {
            return true;
        }
        ServerPlayer attacker = resolveAttacker(source);
        if (attacker == null || !isCurrentPlayer(attacker) || attacker.level() != pet.level()) {
            return true;
        }
        UUID owner = ownerUuid(pet);
        if (owner == null || !owner.equals(attacker.getUUID())) {
            return true;
        }
        GameModes.Mode mode = safeMode(attacker);
        if (mode == null || !isAllowedMode(mode) || !isRecognizedWorldForMode(attacker.level(), mode)
            || mode != GameModes.of(attacker.level())) {
            return true;
        }
        if (!ServerMenu.allowed(attacker) || !hasExactGameType(attacker, mode)) {
            return true;
        }
        if (!writable(attacker)) {
            return true;
        }
        return !settings(attacker, mode).protect();
    }

    // ---- Bedrock-friendly 27-slot ChestMenu ---------------------------------------------------

    private static ItemStack menuIcon(Item item, String name, String... loreLines) {
        ItemStack stack = new ItemStack(item);
        stack.set(DataComponents.CUSTOM_NAME, Component.literal(sanitize(name)));
        if (loreLines.length > 0) {
            List<Component> lore = new ArrayList<>(loreLines.length);
            for (String line : loreLines) {
                lore.add(Component.literal(sanitize(line)));
            }
            stack.set(DataComponents.LORE, new ItemLore(lore));
        }
        return stack;
    }

    private static void populateMenu(ServerPlayer p, SimpleContainer view, GameModes.Mode mode) {
        for (int i = 0; i < MENU_SIZE; i++) {
            view.setItem(i, ItemStack.EMPTY);
        }

        boolean isWritable = writable(p);
        Settings cfg = isWritable ? settings(p, mode) : DEFAULT_SETTINGS;
        long now = currentClock(p);
        long cd = isWritable ? remainingCooldownTicks(now, cfg.lastRecallTick()) : 0L;

        CompanionScan scan = scanOwnedCompanions(p);
        List<TamableAnimal> pets = scan.loaded();
        int notLoaded = scan.notLoaded();
        int sitting = 0;
        int leashed = 0;
        int riding = 0;
        int recallable = 0;
        int sitEligible = 0;
        int standEligible = 0;
        TamableAnimal firstRecallable = null;
        for (TamableAnimal pet : pets) {
            boolean isSit = pet.isOrderedToSit();
            if (isSit) sitting++;
            if (hasLeashRelationship(pet)) leashed++;
            if (pet.isPassenger() || pet.isVehicle()) riding++;
            if (isSafeToMove(p, pet)) {
                if (isSit) {
                    standEligible++;
                } else {
                    sitEligible++;
                    if (!(pet.distanceToSqr(p) <= ALREADY_NEAR_DIST_SQR && Math.abs(pet.getY() - p.getY()) <= 1.5)) {
                        recallable++;
                        if (firstRecallable == null) {
                            firstRecallable = pet;
                        }
                    }
                }
            }
        }
        int shoulder = countShoulderParrots(p);

        if (!isWritable) {
            view.setItem(
                MENU_SLOT_RECALL,
                menuIcon(
                    Items.BONE,
                    "Recall Companions · LOCKED",
                    "Saved settings preserved",
                    "Host review required"
                )
            );
        } else {
            boolean noSafeSpace = cd == 0L && recallable > 0
                && findSafeLanding(p, firstRecallable, Set.of()) == null;
            String recallTitle = cd > 0L
                ? "Recall Companions · COOLDOWN"
                : (noSafeSpace ? "Recall Companions · NO SAFE SPACE" : "Recall Companions · READY");
            String recallStatus = cd > 0L
                ? "Cooldown · " + formatSeconds(cd)
                : (noSafeSpace ? "No safe landing spot nearby" : "Ready · max " + MAX_RECALL_PER_USE + " per whistle");
            view.setItem(
                MENU_SLOT_RECALL,
                menuIcon(
                    Items.BONE,
                    recallTitle,
                    recallStatus,
                    "Skips sitting, leashed, riding, nearby",
                    "Eligible · " + recallable
                )
            );
        }

        String protectState = !isWritable ? "LOCKED" : (cfg.protect() ? "ON" : "OFF");
        view.setItem(
            MENU_SLOT_PROTECT,
            menuIcon(
                Items.SHIELD,
                "Friendly-Fire Protect · " + protectState,
                !isWritable ? "Saved settings preserved" : "Click to toggle " + (cfg.protect() ? "OFF" : "ON"),
                "Mode · " + mode.name()
            )
        );

        view.setItem(
            MENU_SLOT_SIT,
            !isWritable
                ? menuIcon(
                    Items.OAK_STAIRS,
                    "Sit Standing Companions · LOCKED",
                    "Saved settings preserved",
                    "Host review required"
                )
                : menuIcon(
                    Items.OAK_STAIRS,
                    "Sit Standing Companions",
                    "Orders standing pets to sit",
                    "Eligible · " + sitEligible
                )
        );

        view.setItem(
            MENU_SLOT_STAND,
            !isWritable
                ? menuIcon(
                    Items.FEATHER,
                    "Stand Sitting Companions · LOCKED",
                    "Saved settings preserved",
                    "Host review required"
                )
                : menuIcon(
                    Items.FEATHER,
                    "Stand Sitting Companions",
                    "Orders sitting pets to stand",
                    "Eligible · " + standEligible
                )
        );

        view.setItem(
            MENU_SLOT_LIST,
            menuIcon(
                Items.PAPER,
                "Companion Status",
                "Loaded · " + pets.size() + " · Shoulder · " + shoulder + " · Not loaded · " + notLoaded,
                "Sitting · " + sitting + " · Leashed · " + leashed + " · Riding · " + riding,
                "Click to print list"
            )
        );

        view.setItem(
            MENU_SLOT_CLOSE,
            menuIcon(Items.BARRIER, "Close", "Close Pet Recall Whistle")
        );
    }

    static int openMenu(ServerPlayer p) {
        if (!isCurrentPlayer(p) || p.isSpectator()) return 0;
        if (!canUse(p, true)) {
            refuseUse(p, true);
            return 0;
        }
        GameModes.Mode mode = safeMode(p);
        ServerLevel world = p.level();
        GameType openGameType = p.gameMode.getGameModeForPlayer();
        SimpleContainer view = new SimpleContainer(MENU_SIZE);
        populateMenu(p, view, mode);
        var opened = p.openMenu(new SimpleMenuProvider(
            (sync, inv, player) -> new PetRecallMenu(sync, inv, view, p, mode, world, openGameType),
            Component.literal("Pet Recall Whistle")
        ));
        return opened.isPresent() ? 1 : 0;
    }

    static final class PetRecallMenu extends ChestMenu {
        private final ServerPlayer owner;
        private final ServerGamePacketListenerImpl ownerConnection;
        private final SimpleContainer view;
        private final GameModes.Mode mode;
        private final ServerLevel world;
        private final GameType openGameType;

        PetRecallMenu(
            int sync,
            Inventory inventory,
            SimpleContainer view,
            ServerPlayer owner,
            GameModes.Mode mode,
            ServerLevel world,
            GameType openGameType
        ) {
            super(MenuType.GENERIC_9x3, sync, inventory, view, 3);
            this.owner = owner;
            this.ownerConnection = owner.connection;
            this.view = view;
            this.mode = mode;
            this.world = world;
            this.openGameType = openGameType;
        }

        boolean isOwnedBy(ServerPlayer player) {
            return player == owner && owner.connection == ownerConnection && owner.containerMenu == this;
        }

        private void refresh() {
            populateMenu(owner, view, mode);
        }

        @Override
        public boolean stillValid(Player player) {
            return player == owner
                && owner.connection == ownerConnection
                && owner.containerMenu == this
                && canUse(owner, false)
                && safeMode(owner) == mode
                && owner.level() == world
                && owner.gameMode.getGameModeForPlayer() == openGameType;
        }

        @Override
        public ItemStack quickMoveStack(Player player, int slot) {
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
        public void setSelectedBundleItemIndex(int slot, int selected) {}

        @Override
        public void clicked(int slot, int button, ContainerInput action, Player player) {
            if (player != owner || owner.containerMenu != this || owner.connection != ownerConnection) return;
            if (!stillValid(player)) {
                owner.closeContainer();
                return;
            }
            if (!getCarried().isEmpty()
                || (action != ContainerInput.PICKUP && action != ContainerInput.QUICK_MOVE)
                || button < 0 || button > 1 || slot < 0 || slot >= MENU_SIZE) {
                resetQuickCraft();
                sendAllDataToRemote();
                return;
            }

            switch (slot) {
                case MENU_SLOT_RECALL -> {
                    recallInternal(owner, true);
                    if (stillValid(owner)) {
                        refresh();
                        sendAllDataToRemote();
                    }
                }
                case MENU_SLOT_PROTECT -> {
                    if (canRunMenuToggle(owner)) {
                        toggleProtectInternal(owner, true);
                    }
                    if (stillValid(owner)) {
                        refresh();
                        sendAllDataToRemote();
                    }
                }
                case MENU_SLOT_SIT -> {
                    setSittingInternal(owner, true, true);
                    if (stillValid(owner)) {
                        refresh();
                        sendAllDataToRemote();
                    }
                }
                case MENU_SLOT_STAND -> {
                    setSittingInternal(owner, false, true);
                    if (stillValid(owner)) {
                        refresh();
                        sendAllDataToRemote();
                    }
                }
                case MENU_SLOT_LIST -> {
                    listPetsInternal(owner, 1, true);
                    if (stillValid(owner)) {
                        refresh();
                        sendAllDataToRemote();
                    }
                }
                case MENU_SLOT_CLOSE -> owner.closeContainer();
                default -> sendAllDataToRemote();
            }
        }
    }
}
