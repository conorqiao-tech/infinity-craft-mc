package dev.convergence;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.Leashable;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.animal.allay.Allay;
import net.minecraft.world.entity.animal.camel.Camel;
import net.minecraft.world.entity.animal.equine.AbstractChestedHorse;
import net.minecraft.world.entity.animal.equine.AbstractHorse;
import net.minecraft.world.entity.animal.equine.Donkey;
import net.minecraft.world.entity.animal.equine.Horse;
import net.minecraft.world.entity.animal.equine.Llama;
import net.minecraft.world.entity.animal.equine.Mule;
import net.minecraft.world.entity.animal.feline.Cat;
import net.minecraft.world.entity.animal.parrot.Parrot;
import net.minecraft.world.entity.animal.wolf.Wolf;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Safe, anti-dupe passive-mob and own-pet carrier using a plain vanilla Lantern and /carrier commands.
 * Preserves full entity NBT in the player's mode-scoped save state with a fresh UUID on release.
 */
final class MobLantern {
    static final String STATE_KEY = "mob_lantern_v1";
    static final String LEDGER_FILE = "infinity_mob_lantern_ledger.json";
    static final String LEDGER_MIGRATED_FILE = "infinity_mob_lantern_ledger.migrated";
    static final long LEGACY_NBT_LIMIT_BYTES = 64L * 1024L * 1024L;
    static final int FORMAT_VERSION = 1;
    static final int ACTION_COOLDOWN_TICKS = 20;
    static final String PHASE_CARRIED = "carried";
    static final String PHASE_CAPTURING = "capturing";
    static final String PHASE_RELEASING = "releasing";
    static final int MAX_DISPLAY_NAME = 28;
    static final int MAX_OVERLAY_LENGTH = 120;
    static final double MAX_CAPTURE_DIST_SQR = 4.5 * 4.5;
    static final String HELPER_FRIEND_TAG = "convergence_friend";

    private static final Gson LEDGER_GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final Map<MinecraftServer, MobLanternLedger> LEDGERS = new HashMap<>();
    private static final Map<UUID, Integer> LAST_ACTION_TICK = new HashMap<>();
    private static final Set<UUID> IN_FLIGHT_PLAYERS = new HashSet<>();
    private static final Set<UUID> IN_FLIGHT_RELEASES = new HashSet<>();
    static java.util.function.Consumer<ServerPlayer> playerSaver = PlayerPersistence::save;

    static final class MobLanternLedger {
        static final int LEDGER_FORMAT = 1;

        static final class PostRenameSyncException extends IOException {
            PostRenameSyncException(String message, Throwable cause) {
                super(message, cause);
            }
        }

        private final Path file;
        private final Set<UUID> discarded = new LinkedHashSet<>();
        private final Set<UUID> released = new LinkedHashSet<>();
        private final Set<UUID> pendingReleases = new LinkedHashSet<>();
        private boolean corrupt;

        private MobLanternLedger(Path file, boolean corrupt) {
            this.file = file;
            this.corrupt = corrupt;
        }

        private static boolean readUuidArray(JsonReader reader, Set<UUID> out) throws IOException {
            if (reader.peek() != JsonToken.BEGIN_ARRAY) return false;
            reader.beginArray();
            while (reader.hasNext()) {
                if (reader.peek() != JsonToken.STRING) return false;
                UUID id = parseUuid(reader.nextString());
                if (id == null) return false;
                out.add(id);
            }
            reader.endArray();
            return true;
        }

        private static boolean readUuidList(CompoundTag tag, String key, Set<UUID> out) {
            if (!(tag.get(key) instanceof ListTag list)) return false;
            for (Tag el : list) {
                if (!(el instanceof StringTag st)) return false;
                UUID id = parseUuid(st.value());
                if (id == null) return false;
                out.add(id);
            }
            return true;
        }

        private static boolean isConfirmedAbsent(Path p) {
            if (Files.isSymbolicLink(p)) return false;
            boolean exists = Files.exists(p, LinkOption.NOFOLLOW_LINKS);
            boolean notExists = Files.notExists(p, LinkOption.NOFOLLOW_LINKS);
            return !exists && notExists;
        }

        static boolean isWindowsOsName(String osName) {
            return osName != null && osName.toLowerCase(Locale.ROOT).startsWith("windows");
        }

        static boolean isWindowsHost() {
            return isWindowsOsName(System.getProperty("os.name", ""));
        }

        static Path migratedMarker(Path file) {
            Path parent = file.toAbsolutePath().getParent();
            return parent == null ? null : parent.resolve(LEDGER_MIGRATED_FILE);
        }

        static boolean hasSymlinkBetween(Path root, Path target) {
            if (target == null) return true;
            if (root == null) return Files.isSymbolicLink(target);
            Path absRoot = root.toAbsolutePath().normalize();
            Path absTarget = target.toAbsolutePath().normalize();
            if (!absTarget.startsWith(absRoot)) return true;
            Path rel = absRoot.relativize(absTarget);
            Path cur = absRoot;
            for (Path part : rel) {
                cur = cur.resolve(part);
                if (Files.isSymbolicLink(cur)) return true;
            }
            return false;
        }

        private static void fsyncFileAndParent(Path file) throws IOException {
            if (isWindowsHost()) {
                try (FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                    ch.force(true);
                }
                return;
            }
            try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                ch.force(true);
            }
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                try (FileChannel dir = FileChannel.open(parent, StandardOpenOption.READ)) {
                    dir.force(true);
                }
            }
        }

        private static void writeMigratedMarker(Path marker) throws IOException {
            Path parent = marker.toAbsolutePath().getParent();
            if (parent == null) {
                throw new IOException("Mob lantern migrated marker parent directory is missing.");
            }
            Files.createDirectories(parent);
            Path tmp = Files.createTempFile(parent, "infinity_mob_lantern_ledger-migrated-", ".tmp");
            try {
                try (FileChannel ch = FileChannel.open(
                    tmp,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    LinkOption.NOFOLLOW_LINKS
                )) {
                    ByteBuffer buf = ByteBuffer.wrap("1\n".getBytes(StandardCharsets.UTF_8));
                    while (buf.hasRemaining()) {
                        ch.write(buf);
                    }
                    ch.force(true);
                }
                Files.move(tmp, marker, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                if (!isWindowsHost()) {
                    try (FileChannel dir = FileChannel.open(parent, StandardOpenOption.READ)) {
                        dir.force(true);
                    }
                }
            } finally {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                }
            }
        }

        private static boolean readLegacyFile(Path legacy, MobLanternLedger ledger) throws IOException {
            if (!Files.isRegularFile(legacy, LinkOption.NOFOLLOW_LINKS)) return false;
            CompoundTag root;
            try (InputStream in = Files.newInputStream(legacy, LinkOption.NOFOLLOW_LINKS)) {
                root = NbtIo.readCompressed(in, NbtAccounter.create(LEGACY_NBT_LIMIT_BYTES));
            }
            CompoundTag data = root == null ? null : root.getCompound("data").orElse(null);
            if (data == null || data.isEmpty()) return false;
            if (data.contains("format")) {
                if (!(data.get("format") instanceof IntTag) || data.getIntOr("format", 0) != LEDGER_FORMAT) {
                    return false;
                }
                return readUuidList(data, "discarded", ledger.discarded)
                    && readUuidList(data, "released", ledger.released)
                    && readUuidList(data, "pendingReleases", ledger.pendingReleases);
            }
            if (!readUuidList(data, "discarded", ledger.discarded)
                || !readUuidList(data, "released", ledger.released)) {
                return false;
            }
            return !data.contains("pendingReleases")
                || readUuidList(data, "pendingReleases", ledger.pendingReleases);
        }

        private static MobLanternLedger loadLegacyAndMigrate(Path file, Path... candidates) {
            try {
                MobLanternLedger ledger = new MobLanternLedger(file, false);
                for (Path legacy : candidates) {
                    if (legacy == null || isConfirmedAbsent(legacy)) continue;
                    if (!readLegacyFile(legacy, ledger)) {
                        return new MobLanternLedger(file, true);
                    }
                }
                ledger.pendingReleases.removeAll(ledger.discarded);
                ledger.pendingReleases.removeAll(ledger.released);
                ledger.saveSync(ledger.discarded, ledger.released, ledger.pendingReleases);
                return ledger;
            } catch (Exception ex) {
                return new MobLanternLedger(file, true);
            }
        }

        static MobLanternLedger load(Path file) {
            if (file == null) return new MobLanternLedger(null, true);
            Path parent = file.toAbsolutePath().getParent();
            Path worldRoot = parent == null ? null : parent.getParent();
            return load(file, worldRoot);
        }

        static MobLanternLedger load(Path file, Path worldRoot) {
            if (file == null) return new MobLanternLedger(null, true);
            Path parent = file.toAbsolutePath().getParent();
            if (parent == null) return new MobLanternLedger(file, true);
            Path marker = parent.resolve(LEDGER_MIGRATED_FILE);
            if (hasSymlinkBetween(worldRoot, file) || hasSymlinkBetween(worldRoot, marker)) {
                return new MobLanternLedger(file, true);
            }
            if (isConfirmedAbsent(file)) {
                if (!isConfirmedAbsent(marker)) {
                    return new MobLanternLedger(file, true);
                }
                Path legacyOverworld = worldRoot == null ? null
                    : worldRoot.resolve("dimensions").resolve("minecraft").resolve("overworld")
                        .resolve("data").resolve("convergence").resolve("mob_lantern_ledger.dat");
                Path legacyRoot = parent.resolve("convergence").resolve("mob_lantern_ledger.dat");
                if ((legacyOverworld != null && hasSymlinkBetween(worldRoot, legacyOverworld))
                    || hasSymlinkBetween(worldRoot, legacyRoot)) {
                    return new MobLanternLedger(file, true);
                }
                if ((legacyOverworld != null && !isConfirmedAbsent(legacyOverworld)) || !isConfirmedAbsent(legacyRoot)) {
                    return loadLegacyAndMigrate(file, legacyOverworld, legacyRoot);
                }
                return new MobLanternLedger(file, false);
            }
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                return new MobLanternLedger(file, true);
            }
            try {
                fsyncFileAndParent(file);
                byte[] raw = Files.readAllBytes(file);
                String text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(raw))
                    .toString();
                if (text.isBlank()) return new MobLanternLedger(file, true);
                MobLanternLedger ledger = new MobLanternLedger(file, false);
                boolean sawFormat = false;
                boolean sawDiscarded = false;
                boolean sawReleased = false;
                boolean sawPending = false;
                try (JsonReader reader = new JsonReader(new StringReader(text))) {
                    reader.setStrictness(Strictness.STRICT);
                    if (reader.peek() != JsonToken.BEGIN_OBJECT) return new MobLanternLedger(file, true);
                    reader.beginObject();
                    while (reader.hasNext()) {
                        String key = reader.nextName();
                        switch (key) {
                            case "format" -> {
                                if (sawFormat || reader.peek() != JsonToken.NUMBER) {
                                    return new MobLanternLedger(file, true);
                                }
                                if (!"1".equals(reader.nextString())) {
                                    return new MobLanternLedger(file, true);
                                }
                                sawFormat = true;
                            }
                            case "discarded" -> {
                                if (sawDiscarded || !readUuidArray(reader, ledger.discarded)) {
                                    return new MobLanternLedger(file, true);
                                }
                                sawDiscarded = true;
                            }
                            case "released" -> {
                                if (sawReleased || !readUuidArray(reader, ledger.released)) {
                                    return new MobLanternLedger(file, true);
                                }
                                sawReleased = true;
                            }
                            case "pendingReleases" -> {
                                if (sawPending || !readUuidArray(reader, ledger.pendingReleases)) {
                                    return new MobLanternLedger(file, true);
                                }
                                sawPending = true;
                            }
                            default -> {
                                return new MobLanternLedger(file, true);
                            }
                        }
                    }
                    reader.endObject();
                    if (reader.peek() != JsonToken.END_DOCUMENT) {
                        return new MobLanternLedger(file, true);
                    }
                }
                if (!sawFormat || !sawDiscarded || !sawReleased || !sawPending) {
                    return new MobLanternLedger(file, true);
                }
                if (isConfirmedAbsent(marker)) {
                    writeMigratedMarker(marker);
                } else if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) {
                    return new MobLanternLedger(file, true);
                }
                return ledger;
            } catch (Exception ex) {
                return new MobLanternLedger(file, true);
            }
        }

        private void saveSync(Set<UUID> nextDiscarded, Set<UUID> nextReleased, Set<UUID> nextPending) throws IOException {
            if (corrupt || file == null) {
                throw new IOException("Mob lantern ledger is corrupt and preserved read-only.");
            }
            JsonObject root = new JsonObject();
            root.addProperty("format", LEDGER_FORMAT);
            JsonArray dArr = new JsonArray();
            for (UUID id : nextDiscarded) dArr.add(id.toString());
            JsonArray rArr = new JsonArray();
            for (UUID id : nextReleased) rArr.add(id.toString());
            JsonArray pArr = new JsonArray();
            for (UUID id : nextPending) pArr.add(id.toString());
            root.add("discarded", dArr);
            root.add("released", rArr);
            root.add("pendingReleases", pArr);
            byte[] bytes = LEDGER_GSON.toJson(root).getBytes(StandardCharsets.UTF_8);

            Path parent = file.toAbsolutePath().getParent();
            if (parent == null) {
                throw new IOException("Mob lantern ledger parent directory is missing.");
            }
            Files.createDirectories(parent);
            Path tmp = Files.createTempFile(parent, "infinity_mob_lantern_ledger-", ".tmp");
            try {
                try (FileChannel ch = FileChannel.open(
                    tmp,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    LinkOption.NOFOLLOW_LINKS
                )) {
                    ByteBuffer buf = ByteBuffer.wrap(bytes);
                    while (buf.hasRemaining()) {
                        ch.write(buf);
                    }
                    ch.force(true);
                }
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                if (!isWindowsHost()) {
                    try (FileChannel dir = FileChannel.open(parent, StandardOpenOption.READ)) {
                        dir.force(true);
                    } catch (IOException dirEx) {
                        this.corrupt = true;
                        throw new PostRenameSyncException("Mob lantern ledger renamed but parent directory fsync failed.", dirEx);
                    }
                }
                Path marker = migratedMarker(file);
                if (marker != null && isConfirmedAbsent(marker)) {
                    try {
                        writeMigratedMarker(marker);
                    } catch (IOException markerEx) {
                        this.corrupt = true;
                        throw new PostRenameSyncException("Mob lantern ledger renamed but migrated marker write failed.", markerEx);
                    }
                }
            } finally {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                }
            }
        }

        private void commit(Set<UUID> nextDiscarded, Set<UUID> nextReleased, Set<UUID> nextPending) {
            discarded.clear();
            discarded.addAll(nextDiscarded);
            released.clear();
            released.addAll(nextReleased);
            pendingReleases.clear();
            pendingReleases.addAll(nextPending);
        }

        boolean isCorrupt() {
            return corrupt;
        }

        boolean isDiscarded(UUID uuid) {
            return uuid != null && discarded.contains(uuid);
        }

        boolean isReleased(UUID uuid) {
            return uuid != null && released.contains(uuid);
        }

        boolean isPendingRelease(UUID uuid) {
            return uuid != null && pendingReleases.contains(uuid);
        }

        boolean isKnown(UUID uuid) {
            return uuid != null && (discarded.contains(uuid) || released.contains(uuid) || pendingReleases.contains(uuid));
        }

        void markPendingRelease(UUID uuid) throws IOException {
            if (corrupt || uuid == null || discarded.contains(uuid) || released.contains(uuid) || pendingReleases.contains(uuid)) {
                return;
            }
            Set<UUID> nextDiscarded = new LinkedHashSet<>(discarded);
            Set<UUID> nextReleased = new LinkedHashSet<>(released);
            Set<UUID> nextPending = new LinkedHashSet<>(pendingReleases);
            nextPending.add(uuid);
            try {
                saveSync(nextDiscarded, nextReleased, nextPending);
            } catch (PostRenameSyncException ex) {
                commit(nextDiscarded, nextReleased, nextPending);
                throw ex;
            }
            commit(nextDiscarded, nextReleased, nextPending);
        }

        /**
         * Fences {@code uuid} in {@code discarded}. The {@code released} set is strictly monotonic
         * (append-only) so a later capture of a previously released mob never clears its release record.
         */
        void markDiscarded(UUID uuid) throws IOException {
            if (corrupt || uuid == null) return;
            if (!pendingReleases.contains(uuid) && discarded.contains(uuid)) return;
            Set<UUID> nextDiscarded = new LinkedHashSet<>(discarded);
            Set<UUID> nextReleased = new LinkedHashSet<>(released);
            Set<UUID> nextPending = new LinkedHashSet<>(pendingReleases);
            nextPending.remove(uuid);
            nextDiscarded.add(uuid);
            try {
                saveSync(nextDiscarded, nextReleased, nextPending);
            } catch (PostRenameSyncException ex) {
                commit(nextDiscarded, nextReleased, nextPending);
                throw ex;
            }
            commit(nextDiscarded, nextReleased, nextPending);
        }

        void markReleased(UUID uuid) throws IOException {
            if (corrupt || uuid == null || discarded.contains(uuid)) return;
            if (!pendingReleases.contains(uuid) && released.contains(uuid)) return;
            Set<UUID> nextDiscarded = new LinkedHashSet<>(discarded);
            Set<UUID> nextReleased = new LinkedHashSet<>(released);
            Set<UUID> nextPending = new LinkedHashSet<>(pendingReleases);
            nextPending.remove(uuid);
            nextReleased.add(uuid);
            try {
                saveSync(nextDiscarded, nextReleased, nextPending);
            } catch (PostRenameSyncException ex) {
                commit(nextDiscarded, nextReleased, nextPending);
                throw ex;
            }
            commit(nextDiscarded, nextReleased, nextPending);
        }
    }

    private static MobLanternLedger ledger(MinecraftServer server) {
        return LEDGERS.computeIfAbsent(
            server,
            s -> {
                Path worldRoot = s.getWorldPath(LevelResource.ROOT);
                return MobLanternLedger.load(worldRoot.resolve("data").resolve(LEDGER_FILE), worldRoot);
            });
    }

    static MobLanternLedger ledgerForTest(MinecraftServer server) {
        return ledger(server);
    }

    static void saveCarrierStateVerified(ServerPlayer p, CompoundTag expectedCarrier) throws IOException {
        MinecraftServer server = p.level().getServer();
        if (server == null) {
            throw new IOException("Server unavailable during carrier player save verification.");
        }
        playerSaver.accept(p);
        Path worldRoot = server.getWorldPath(LevelResource.ROOT);
        Path playerFile = server.getWorldPath(LevelResource.PLAYER_DATA_DIR).resolve(p.getStringUUID() + ".dat");
        if (MobLanternLedger.hasSymlinkBetween(worldRoot, playerFile)
            || !Files.isRegularFile(playerFile, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Player data file missing or unsafe after carrier save.");
        }
        CompoundTag saved;
        try (InputStream in = Files.newInputStream(playerFile, LinkOption.NOFOLLOW_LINKS)) {
            saved = NbtIo.readCompressed(in, NbtAccounter.create(LEGACY_NBT_LIMIT_BYTES));
        }
        CompoundTag modes = saved == null ? null : saved.getCompound("InfinityModes").orElse(null);
        if (expectedCarrier == null) {
            if (modes != null && modes.contains(STATE_KEY)) {
                throw new IOException("Carrier state remained on disk after clear.");
            }
        } else {
            CompoundTag diskCarrier = modes == null ? null : modes.getCompound(STATE_KEY).orElse(null);
            if (diskCarrier == null || !expectedCarrier.equals(diskCarrier)) {
                throw new IOException("Carrier state on disk did not match expected state.");
            }
        }
        MobLanternLedger.fsyncFileAndParent(playerFile);
    }

    static void resetCooldownForTest(UUID playerId) {
        if (playerId != null) {
            LAST_ACTION_TICK.remove(playerId);
        }
    }

    private static boolean isOnCooldown(ServerPlayer p, MinecraftServer server) {
        Integer last = LAST_ACTION_TICK.get(p.getUUID());
        if (last == null || server == null) return false;
        int now = server.getTickCount();
        return now >= last && (now - last) < ACTION_COOLDOWN_TICKS;
    }

    private static void recordCooldown(ServerPlayer p, MinecraftServer server) {
        if (p != null && server != null) {
            LAST_ACTION_TICK.put(p.getUUID(), server.getTickCount());
        }
    }

    private static final List<String> TRANSIENT_TAGS = List.of(
        "Pos", "Motion", "Rotation", "UUID", "Leash", "Passengers", "FallDistance", "PortalCooldown");

    private static final Set<EntityType<?>> ALLOWED_TYPES = Set.of(
        EntityTypes.VILLAGER,
        EntityTypes.COW,
        EntityTypes.MOOSHROOM,
        EntityTypes.SHEEP,
        EntityTypes.PIG,
        EntityTypes.CHICKEN,
        EntityTypes.BEE,
        EntityTypes.RABBIT,
        EntityTypes.FOX,
        EntityTypes.FROG,
        EntityTypes.TURTLE,
        EntityTypes.AXOLOTL,
        EntityTypes.GOAT,
        EntityTypes.PANDA,
        EntityTypes.SNIFFER,
        EntityTypes.ARMADILLO,
        EntityTypes.ALLAY,
        EntityTypes.HORSE,
        EntityTypes.DONKEY,
        EntityTypes.MULE,
        EntityTypes.LLAMA,
        EntityTypes.TRADER_LLAMA,
        EntityTypes.CAMEL,
        EntityTypes.WOLF,
        EntityTypes.CAT,
        EntityTypes.PARROT);

    private MobLantern() {}

    record CarriedInfo(
        String mode, String type, String displayName, CompoundTag entityTag,
        String phase, String sourceUuid, String sourceDim, int sourceChunkX, int sourceChunkZ,
        String releaseUuid, String releaseDim, int releaseChunkX, int releaseChunkZ) {}

    static void register() {
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            LEDGERS.clear();
            LAST_ACTION_TICK.clear();
            IN_FLIGHT_PLAYERS.clear();
            IN_FLIGHT_RELEASES.clear();
        });
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            UUID id = handler.player.getUUID();
            ServerPlayer joined = server.getPlayerList().getPlayer(id);
            if (joined == null || joined == handler.player) {
                LAST_ACTION_TICK.remove(id);
            }
        });
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> reconcilePending(handler.player));
        ServerEntityEvents.ENTITY_LOAD.register(MobLantern::onEntityLoad);
        UseEntityCallback.EVENT.register(MobLantern::useEntity);
        UseBlockCallback.EVENT.register(MobLantern::useBlock);
        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> dispatcher.register(
            Commands.literal("carrier")
                .executes(ctx -> statusCommand(ctx.getSource().getPlayerOrException()))
                .then(Commands.literal("status").executes(ctx -> statusCommand(ctx.getSource().getPlayerOrException())))
                .then(Commands.literal("release").executes(ctx -> releaseCommand(ctx.getSource().getPlayerOrException())))));
    }

    // ---- Shared security & world gates ---------------------------------------------------------

    static boolean isCurrentPlayer(ServerPlayer p) {
        return p != null && !p.isRemoved() && !p.hasDisconnected() && p.connection != null
            && p.level().getServer() != null
            && p.level().getServer().getPlayerList().getPlayer(p.getUUID()) == p;
    }

    static boolean isAllowedMode(GameModes.Mode mode) {
        return mode == GameModes.Mode.SURVIVAL || mode == GameModes.Mode.HARDCORE || mode == GameModes.Mode.CREATIVE;
    }

    static boolean usable(ServerPlayer p) {
        if (!isCurrentPlayer(p) || !ServerMenu.allowed(p) || !p.isAlive() || p.isSpectator()
            || p.gameMode.getGameModeForPlayer() == GameType.ADVENTURE) return false;
        GameModes.Mode mode = safeCurrentMode(p);
        return mode != null && isAllowedMode(mode) && GameModes.of(p.level()) == mode;
    }

    private static GameModes.Mode safeCurrentMode(ServerPlayer p) {
        try {
            return GameModes.current(p);
        } catch (IllegalStateException ex) {
            return null;
        }
    }

    static boolean isPlainLantern(ItemStack stack) {
        return !stack.isEmpty()
            && stack.is(Items.LANTERN)
            && stack.getCount() >= 1
            && stack.getCount() <= stack.getMaxStackSize()
            && stack.getComponentsPatch().isEmpty()
            && !Convergence.custom(stack)
            && !ServerMenu.isNavigator(stack);
    }

    static boolean editable(ServerPlayer p, ServerLevel level, BlockPos pos) {
        return level.isInWorldBounds(pos)
            && level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) != null
            && level.getWorldBorder().isWithinBounds(pos)
            && level.mayInteract(p, pos)
            && p.mayInteract(level, pos);
    }

    // ---- Forward-compatible NBT persistence ----------------------------------------------------

    /** True if STATE_KEY is absent or holds a structurally valid format-1 carrier record. */
    static boolean writable(ServerPlayer p) {
        CompoundTag root = GameModes.state(p);
        if (!root.contains(STATE_KEY)) return true;
        return readCarried(p) != null;
    }

    static boolean hasSavedEntry(ServerPlayer p) {
        return GameModes.state(p).contains(STATE_KEY);
    }

    private static UUID parseUuid(String raw) {
        if (raw == null || raw.length() != 36) return null;
        try {
            UUID id = UUID.fromString(raw);
            return id.toString().equalsIgnoreCase(raw) ? id : null;
        } catch (IllegalArgumentException bad) {
            return null;
        }
    }

    private static ResourceKey<Level> parseDimension(String dim) {
        Identifier id = Identifier.tryParse(dim);
        return id == null ? null : ResourceKey.create(Registries.DIMENSION, id);
    }

    private static boolean hasTransferFields(CompoundTag tag, String prefix) {
        return tag.get(prefix + "Uuid") instanceof StringTag
            && parseUuid(tag.getStringOr(prefix + "Uuid", "")) != null
            && tag.get(prefix + "Dim") instanceof StringTag
            && parseDimension(tag.getStringOr(prefix + "Dim", "")) != null
            && tag.get(prefix + "ChunkX") instanceof IntTag
            && tag.get(prefix + "ChunkZ") instanceof IntTag;
    }

    private static void clearReleaseFields(CompoundTag tag) {
        tag.remove("releaseUuid");
        tag.remove("releaseDim");
        tag.remove("releaseChunkX");
        tag.remove("releaseChunkZ");
    }

    private static Entity findAliveEntity(MinecraftServer server, UUID uuid) {
        if (server == null || uuid == null) return null;
        for (ServerLevel lvl : server.getAllLevels()) {
            Entity entity = lvl.getEntity(uuid);
            if (entity != null && entity.isAlive() && !entity.isRemoved()) return entity;
        }
        return null;
    }

    private static boolean validateOptionalTransferFields(CompoundTag saved, String prefix) {
        String uuidKey = prefix + "Uuid";
        String dimKey = prefix + "Dim";
        String cxKey = prefix + "ChunkX";
        String czKey = prefix + "ChunkZ";
        if (saved.contains(uuidKey) && (!(saved.get(uuidKey) instanceof StringTag)
            || parseUuid(saved.getStringOr(uuidKey, "")) == null)) {
            return false;
        }
        if (saved.contains(dimKey) && (!(saved.get(dimKey) instanceof StringTag)
            || parseDimension(saved.getStringOr(dimKey, "")) == null)) {
            return false;
        }
        if (saved.contains(cxKey) && !(saved.get(cxKey) instanceof IntTag)) return false;
        return !saved.contains(czKey) || saved.get(czKey) instanceof IntTag;
    }

    /** Returns the validated format-1 carried mob, or null if absent or malformed/future format. */
    static CarriedInfo readCarried(ServerPlayer p) {
        CompoundTag root = GameModes.state(p);
        if (!root.contains(STATE_KEY)) return null;
        CompoundTag saved = root.getCompound(STATE_KEY).orElse(null);
        if (saved == null
            || !(saved.get("format") instanceof IntTag)
            || saved.getIntOr("format", -1) != FORMAT_VERSION
            || !(saved.get("mode") instanceof StringTag)
            || !(saved.get("type") instanceof StringTag)
            || !(saved.get("displayName") instanceof StringTag)
            || !(saved.get("entityTag") instanceof CompoundTag)) {
            return null;
        }
        String phase = PHASE_CARRIED;
        if (saved.contains("phase")) {
            if (!(saved.get("phase") instanceof StringTag)) return null;
            phase = saved.getStringOr("phase", "");
            if (!PHASE_CARRIED.equals(phase) && !PHASE_CAPTURING.equals(phase) && !PHASE_RELEASING.equals(phase)) {
                return null;
            }
        }
        // Strictly validate every optional transfer field whenever present, regardless of phase.
        if (!validateOptionalTransferFields(saved, "source") || !validateOptionalTransferFields(saved, "release")) {
            return null;
        }
        if (PHASE_CAPTURING.equals(phase) && !hasTransferFields(saved, "source")) return null;
        if (PHASE_RELEASING.equals(phase) && !hasTransferFields(saved, "release")) return null;
        String mode = saved.getStringOr("mode", "");
        String type = saved.getStringOr("type", "");
        String displayName = sanitize(saved.getStringOr("displayName", ""), MAX_DISPLAY_NAME);
        CompoundTag entityTag = saved.getCompoundOrEmpty("entityTag");
        if (mode.isEmpty() || type.isEmpty() || entityTag.isEmpty()) return null;
        return new CarriedInfo(
            mode, type, displayName.isEmpty() ? "Mob" : displayName, entityTag, phase,
            saved.getStringOr("sourceUuid", ""), saved.getStringOr("sourceDim", ""),
            saved.getIntOr("sourceChunkX", 0), saved.getIntOr("sourceChunkZ", 0),
            saved.getStringOr("releaseUuid", ""), saved.getStringOr("releaseDim", ""),
            saved.getIntOr("releaseChunkX", 0), saved.getIntOr("releaseChunkZ", 0));
    }

    /**
     * Reconciles interrupted capture/release records strictly against the durable overworld
     * MobLanternLedger — independent of whether source/release chunks are loaded.
     */
    static boolean reconcilePending(ServerPlayer p) {
        if (!isCurrentPlayer(p) || IN_FLIGHT_PLAYERS.contains(p.getUUID())) return false;
        CarriedInfo info = readCarried(p);
        if (info == null || PHASE_CARRIED.equals(info.phase())) return true;
        MinecraftServer server = p.level().getServer();
        if (server == null) return false;
        ServerLevel overworld = server.overworld();
        MobLanternLedger state = ledger(server);
        if (state.isCorrupt()) return false;
        if (PHASE_CAPTURING.equals(info.phase())) {
            UUID sourceUuid = parseUuid(info.sourceUuid());
            if (state.isDiscarded(sourceUuid)) {
                Entity live = findAliveEntity(server, sourceUuid);
                if (live != null) live.discard();
                CompoundTag committed = GameModes.state(p).getCompoundOrEmpty(STATE_KEY).copy();
                committed.putString("phase", PHASE_CARRIED);
                clearReleaseFields(committed);
                GameModes.state(p).put(STATE_KEY, committed);
                PlayerPersistence.save(p);
                return true;
            }
            GameModes.state(p).remove(STATE_KEY);
            PlayerPersistence.save(p);
            return true;
        }
        if (PHASE_RELEASING.equals(info.phase())) {
            UUID releaseUuid = parseUuid(info.releaseUuid());
            if (state.isReleased(releaseUuid)) {
                GameModes.state(p).remove(STATE_KEY);
                PlayerPersistence.save(p);
                return true;
            }
            if (overworld.noSave()) return false;
            // Fence off any half-flushed world copy before reverting the player's carrier record.
            try {
                state.markDiscarded(releaseUuid);
            } catch (IOException ex) {
                return false;
            }
            Entity live = findAliveEntity(server, releaseUuid);
            if (live != null) live.discard();
            CompoundTag reverted = GameModes.state(p).getCompoundOrEmpty(STATE_KEY).copy();
            reverted.putString("phase", PHASE_CARRIED);
            clearReleaseFields(reverted);
            GameModes.state(p).put(STATE_KEY, reverted);
            PlayerPersistence.save(p);
            return true;
        }
        return false;
    }

    private static void onEntityLoad(Entity entity, ServerLevel world) {
        if (entity == null || entity.isRemoved() || world.getServer() == null) return;
        MinecraftServer server = world.getServer();
        MobLanternLedger state = ledger(server);
        if (state.isCorrupt()) return;
        UUID entityId = entity.getUUID();
        if (state.isDiscarded(entityId)) {
            entity.discard();
            return;
        }
        if (state.isPendingRelease(entityId) && !state.isReleased(entityId) && !IN_FLIGHT_RELEASES.contains(entityId)) {
            if (!server.overworld().noSave()) {
                try {
                    state.markDiscarded(entityId);
                } catch (IOException ignored) {
                }
            }
            entity.discard();
            return;
        }
        String idStr = entityId.toString();
        for (ServerPlayer player : List.copyOf(server.getPlayerList().getPlayers())) {
            if (IN_FLIGHT_PLAYERS.contains(player.getUUID())) continue;
            CarriedInfo info = readCarried(player);
            if (info == null) continue;
            if ((PHASE_CAPTURING.equals(info.phase()) && idStr.equals(info.sourceUuid()))
                || (PHASE_RELEASING.equals(info.phase()) && idStr.equals(info.releaseUuid()))) {
                reconcilePending(player);
            }
        }
    }

    private static boolean isAllowedModeName(String modeName) {
        return "SURVIVAL".equals(modeName) || "HARDCORE".equals(modeName) || "CREATIVE".equals(modeName);
    }

    private static EntityType<?> allowedTypeById(String typeId) {
        Identifier key = Identifier.tryParse(typeId);
        if (key == null) return null;
        EntityType<?> type = BuiltInRegistries.ENTITY_TYPE.getOptional(key).orElse(null);
        return type != null && ALLOWED_TYPES.contains(type) ? type : null;
    }

    private static void stripTransientTags(CompoundTag tag) {
        for (String key : TRANSIENT_TAGS) tag.remove(key);
    }

    // ---- Text sanitization ---------------------------------------------------------------------

    static String sanitize(String raw, int maxCodePoints) {
        if (raw == null || raw.isEmpty() || maxCodePoints <= 0) return "";
        StringBuilder out = new StringBuilder(Math.min(raw.length(), maxCodePoints * 2));
        boolean pendingSpace = false;
        int written = 0;
        for (int i = 0; i < raw.length() && written < maxCodePoints; ) {
            int cp = raw.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == '§') {
                if (i < raw.length()) i += Character.charCount(raw.codePointAt(i));
                continue;
            }
            if (isUnsafeCodePoint(cp)) continue;
            if (Character.isWhitespace(cp)) {
                if (out.length() > 0) pendingSpace = true;
                continue;
            }
            if (pendingSpace) {
                if (written + 1 >= maxCodePoints) break;
                out.append(' ');
                written++;
                pendingSpace = false;
            }
            out.appendCodePoint(cp);
            written++;
        }
        return out.toString().trim();
    }

    private static boolean isUnsafeCodePoint(int cp) {
        return cp <= 0x1F
            || (cp >= 0x7F && cp <= 0x9F)
            || cp == 0x061C
            || (cp >= 0x200B && cp <= 0x200F)
            || (cp >= 0x202A && cp <= 0x202E)
            || (cp >= 0x2060 && cp <= 0x206F)
            || cp == 0xFEFF;
    }

    static String clampOverlay(String raw) {
        String clean = sanitize(raw, MAX_OVERLAY_LENGTH);
        return clean.isEmpty() ? "Mob Lantern" : clean;
    }

    private static void overlay(ServerPlayer p, String message) {
        QuickHudPanel.yieldHud(p);
        p.sendOverlayMessage(Component.literal(clampOverlay(message)));
    }

    // ---- Eligibility rules ---------------------------------------------------------------------

    /** Returns null if entity can be safely captured by player, or a short refusal reason. */
    static String checkEligible(ServerPlayer p, Entity entity) {
        if (entity == null || entity.isRemoved() || !entity.isAlive()) {
            return "That mob is no longer available.";
        }
        if (entity instanceof Player) {
            return "Players cannot be carried.";
        }
        if (entity.entityTags().contains(HELPER_FRIEND_TAG) || entity.entityTags().contains(AgentCompanions.TAG)) {
            return "Helper companions cannot be carried.";
        }
        if (!(entity instanceof Mob mob) || mob.isDeadOrDying()) {
            return "Only living passive mobs and your pets can be carried.";
        }
        if (entity instanceof Enemy) {
            return "Hostile mobs cannot be carried.";
        }
        if (entity.isVehicle()) {
            return "Dismount passengers before capturing.";
        }
        if (entity.isPassenger()) {
            return "Cannot capture a mob riding something.";
        }
        if (entity instanceof Leashable leashable && leashable.isLeashed()) {
            return "Unleash this mob before capturing.";
        }
        EntityType<?> type = entity.getType();
        if (!ALLOWED_TYPES.contains(type)) {
            return "This creature cannot be carried in a lantern.";
        }
        if (entity instanceof Allay allay) {
            if (!allay.getMainHandItem().isEmpty() || !allay.getOffhandItem().isEmpty()
                || !allay.getInventory().isEmpty()) {
                return "Take all items from this Allay before capturing.";
            }
            return null;
        }
        if (entity instanceof Horse || entity instanceof Donkey || entity instanceof Mule
            || entity instanceof Llama || entity instanceof Camel) {
            if (mob.isSaddled() || !mob.getItemBySlot(EquipmentSlot.SADDLE).isEmpty()) {
                return "Remove the saddle before capturing.";
            }
            if (mob.isWearingBodyArmor() || !mob.getItemBySlot(EquipmentSlot.BODY).isEmpty()) {
                return "Remove armor or carpet before capturing.";
            }
            if (entity instanceof AbstractChestedHorse chested && chested.hasChest()) {
                return "Remove the chest before capturing.";
            }
            if (entity instanceof AbstractHorse horse) {
                if (horse.isTamed() && horse.getOwnerReference() != null && !horse.getOwnerReference().matches(p)) {
                    return "You cannot carry another player's mount.";
                }
                int size = horse.getInventorySize();
                for (int i = 0; i < size; i++) {
                    var access = horse.getSlot(AbstractHorse.INVENTORY_SLOT_OFFSET + i);
                    if (access != null && !access.get().isEmpty()) {
                        return "Empty this mount's inventory before capturing.";
                    }
                }
            }
            return null;
        }
        if (entity instanceof Wolf || entity instanceof Cat || entity instanceof Parrot) {
            TamableAnimal tame = (TamableAnimal) entity;
            if (tame.isTame() && !tame.isOwnedBy(p)) {
                return "You cannot carry another player's pet.";
            }
            return null;
        }
        return null;
    }

    // ---- Callbacks -----------------------------------------------------------------------------

    static InteractionResult useEntity(Player player, Level level, InteractionHand hand, Entity entity, EntityHitResult hit) {
        if (!(player instanceof ServerPlayer p) || !(level instanceof ServerLevel world)
            || hand != InteractionHand.MAIN_HAND || !p.isShiftKeyDown()
            || !isPlainLantern(p.getMainHandItem())) {
            return InteractionResult.PASS;
        }
        if (!usable(p) || entity == null || entity.level() != world) {
            return InteractionResult.PASS;
        }
        capture(p, entity);
        return InteractionResult.SUCCESS;
    }

    static InteractionResult useBlock(Player player, Level level, InteractionHand hand, BlockHitResult hit) {
        if (!(player instanceof ServerPlayer p) || !(level instanceof ServerLevel world)
            || hand != InteractionHand.MAIN_HAND || !p.isShiftKeyDown()
            || !isPlainLantern(p.getMainHandItem())) {
            return InteractionResult.PASS;
        }
        // CanonLanterns uses Lantern / Soul Lantern on Note Blocks; never steal that click.
        BlockPos pos = hit.getBlockPos();
        if (!world.isInWorldBounds(pos) || world.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == null) {
            return InteractionResult.PASS;
        }
        if (world.getBlockState(pos).is(Blocks.NOTE_BLOCK)) {
            return InteractionResult.PASS;
        }
        if (!isCurrentPlayer(p) || !ServerMenu.allowed(p) || !p.isAlive() || p.isSpectator()
            || p.gameMode.getGameModeForPlayer() == GameType.ADVENTURE
            || !hasSavedEntry(p)) {
            return InteractionResult.PASS;
        }
        if (!usable(p)) {
            return InteractionResult.PASS;
        }
        BlockPos target = hit.getBlockPos().relative(hit.getDirection());
        releaseAt(p, world, target);
        return InteractionResult.SUCCESS;
    }

    // ---- Capture -------------------------------------------------------------------------------

    static boolean capture(ServerPlayer p, Entity entity) {
        if (!usable(p)) {
            if (isCurrentPlayer(p)) overlay(p, "Switch to Survival, Hardcore, or Creative to carry mobs.");
            return false;
        }
        if (!isPlainLantern(p.getMainHandItem())) {
            overlay(p, "Hold a plain Lantern to capture a mob.");
            return false;
        }
        ServerLevel level = p.level();
        MinecraftServer server = level.getServer();
        if (server == null || level.noSave() || server.overworld().noSave()) {
            overlay(p, "World saving is disabled right now; mob carrier capture is paused.");
            return false;
        }
        if (isOnCooldown(p, server)) {
            overlay(p, "Wait a moment before using the mob carrier again.");
            return false;
        }
        MobLanternLedger state = ledger(server);
        if (state.isCorrupt()) {
            overlay(p, "Mob carrier ledger needs host review; capture paused to protect data.");
            return false;
        }
        reconcilePending(p);
        if (hasSavedEntry(p)) {
            if (!writable(p)) {
                overlay(p, "Saved carrier data needs host review; data preserved.");
            } else {
                CarriedInfo existing = readCarried(p);
                if (existing != null && !PHASE_CARRIED.equals(existing.phase())) {
                    overlay(p, "Previous carrier transfer is finishing; visit that chunk first.");
                } else {
                    overlay(p, "Already carrying " + (existing == null ? "a mob" : existing.displayName()) + " • /carrier release");
                }
            }
            return false;
        }
        if (entity == null || entity.level() != level) {
            overlay(p, "That mob is no longer available.");
            return false;
        }
        if (state.isDiscarded(entity.getUUID()) || state.isPendingRelease(entity.getUUID())) {
            overlay(p, "That mob transfer is still finalizing; try again later.");
            return false;
        }
        if (p.distanceToSqr(entity) > MAX_CAPTURE_DIST_SQR) {
            overlay(p, "Move closer to capture that mob.");
            return false;
        }
        BlockPos pos = entity.blockPosition();
        if (!editable(p, level, pos)) {
            overlay(p, "You cannot interact with mobs here.");
            return false;
        }
        String refusal = checkEligible(p, entity);
        if (refusal != null) {
            overlay(p, refusal);
            return false;
        }
        GameModes.Mode mode = safeCurrentMode(p);
        if (mode == null || !isAllowedMode(mode)) return false;

        Identifier typeKey = EntityType.getKey(entity.getType());
        if (typeKey == null) {
            overlay(p, "Could not identify that mob.");
            return false;
        }
        String typeId = typeKey.toString();

        ProblemReporter.Collector problems = new ProblemReporter.Collector();
        TagValueOutput output = TagValueOutput.createWithContext(problems, level.registryAccess());
        boolean savedOk = entity.save(output);
        if (!savedOk || problems.hasAnyProblems()) {
            overlay(p, "Could not safely save that mob; nothing changed.");
            return false;
        }
        CompoundTag entityTag = output.buildResult();
        String savedId = entityTag.getStringOr("id", "");
        if (savedId.isEmpty() || !savedId.equals(typeId)) {
            overlay(p, "Could not verify mob identity; nothing changed.");
            return false;
        }
        stripTransientTags(entityTag);

        String rawName = entity.hasCustomName() && entity.getCustomName() != null
            ? entity.getCustomName().getString()
            : entity.getType().getDescription().getString();
        String displayName = sanitize(rawName, MAX_DISPLAY_NAME);
        if (displayName.isEmpty()) displayName = "Mob";

        if (entity.isRemoved() || !entity.isAlive() || hasSavedEntry(p)) {
            overlay(p, "That mob is no longer available.");
            return false;
        }

        UUID sourceUuid = entity.getUUID();
        CompoundTag carrier = new CompoundTag();
        carrier.putInt("format", FORMAT_VERSION);
        carrier.putString("phase", PHASE_CAPTURING);
        carrier.putString("mode", mode.name());
        carrier.putString("type", typeId);
        carrier.putString("displayName", displayName);
        carrier.put("entityTag", entityTag);
        carrier.putString("sourceUuid", sourceUuid.toString());
        carrier.putString("sourceDim", level.dimension().identifier().toString());
        carrier.putInt("sourceChunkX", pos.getX() >> 4);
        carrier.putInt("sourceChunkZ", pos.getZ() >> 4);

        // Ensure even a newly spawned mob is durable on disk before touching player state,
        // then commit discard atomically to the dedicated fsynced MobLanternLedger file.
        Vec3 fx = entity.position();
        recordCooldown(p, server);
        IN_FLIGHT_PLAYERS.add(p.getUUID());
        boolean discardedCommitted = false;
        try {
            level.save(null, true, false);
            GameModes.state(p).put(STATE_KEY, carrier);
            saveCarrierStateVerified(p, carrier);
            state.markDiscarded(sourceUuid);
            discardedCommitted = true;
            entity.discard();
            level.save(null, true, false);
            CompoundTag committed = carrier.copy();
            committed.putString("phase", PHASE_CARRIED);
            GameModes.state(p).put(STATE_KEY, committed);
            PlayerPersistence.save(p);
        } catch (MobLanternLedger.PostRenameSyncException ex) {
            overlay(p, "Carrier ledger sync uncertain; paused safely until server restart.");
            return false;
        } catch (Throwable t) {
            if (t instanceof MobLanternLedger.PostRenameSyncException) {
                overlay(p, "Carrier ledger sync uncertain; paused safely until server restart.");
                return false;
            }
            if (!discardedCommitted) {
                try {
                    GameModes.state(p).remove(STATE_KEY);
                    playerSaver.accept(p);
                } catch (Throwable revertEx) {
                    t.addSuppressed(revertEx);
                }
            }
            if (t instanceof IOException) {
                overlay(p, "Could not save carrier ledger; mob stayed in the world.");
                return false;
            }
            if (t instanceof RuntimeException re) throw re;
            if (t instanceof Error err) throw err;
            throw new IllegalStateException("Unexpected error during MobLantern capture", t);
        } finally {
            IN_FLIGHT_PLAYERS.remove(p.getUUID());
        }

        playEffects(level, fx, 1.25F);
        overlay(p, "Captured " + displayName + " • /carrier release");
        return true;
    }

    // ---- Release -------------------------------------------------------------------------------

    static boolean isHazardous(BlockState state) {
        return state.is(Blocks.LAVA)
            || state.getFluidState().is(FluidTags.LAVA)
            || state.is(BlockTags.FIRE)
            || state.is(Blocks.FIRE)
            || state.is(Blocks.SOUL_FIRE)
            || state.is(Blocks.MAGMA_BLOCK)
            || state.is(Blocks.CACTUS)
            || state.is(Blocks.WITHER_ROSE)
            || state.is(Blocks.SWEET_BERRY_BUSH)
            || state.is(Blocks.POWDER_SNOW)
            || state.is(BlockTags.CAMPFIRES)
            || state.is(Blocks.CAMPFIRE)
            || state.is(Blocks.SOUL_CAMPFIRE);
    }

    static boolean isSafeSpace(ServerPlayer p, ServerLevel level, BlockPos feet) {
        BlockPos head = feet.above();
        BlockPos floor = feet.below();
        if (!editable(p, level, feet) || !editable(p, level, head)) return false;
        BlockState feetState = level.getBlockState(feet);
        BlockState headState = level.getBlockState(head);
        BlockState floorState = level.getBlockState(floor);
        if (isHazardous(feetState) || isHazardous(headState) || isHazardous(floorState)) return false;
        return feetState.getCollisionShape(level, feet).isEmpty()
            && headState.getCollisionShape(level, head).isEmpty();
    }

    private static boolean boxClearAndSafe(ServerPlayer p, ServerLevel level, Entity entity) {
        if (!level.noCollision(entity)) return false;
        AABB box = entity.getBoundingBox().deflate(1.0E-4);
        int minX = Mth.floor(box.minX);
        int minY = Mth.floor(box.minY);
        int minZ = Mth.floor(box.minZ);
        int maxX = Mth.floor(box.maxX);
        int maxY = Mth.floor(box.maxY);
        int maxZ = Mth.floor(box.maxZ);
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int x = minX; x <= maxX; x++) {
            for (int y = minY; y <= maxY; y++) {
                for (int z = minZ; z <= maxZ; z++) {
                    cursor.set(x, y, z);
                    if (!editable(p, level, cursor) || isHazardous(level.getBlockState(cursor))) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    static boolean releaseAt(ServerPlayer p, ServerLevel level, BlockPos feet) {
        return releaseAt(p, level, feet, false);
    }

    private static boolean releaseAt(ServerPlayer p, ServerLevel level, BlockPos feet, boolean quietSpaceFailure) {
        if (!usable(p) || p.level() != level) {
            if (isCurrentPlayer(p)) overlay(p, "Cannot release a mob in this mode.");
            return false;
        }
        if (!hasSavedEntry(p)) {
            overlay(p, "You are not carrying a mob.");
            return false;
        }
        MinecraftServer server = level.getServer();
        if (server == null || level.noSave() || server.overworld().noSave()) {
            overlay(p, "World saving is disabled right now; mob carrier release is paused.");
            return false;
        }
        if (isOnCooldown(p, server)) {
            overlay(p, "Wait a moment before using the mob carrier again.");
            return false;
        }
        MobLanternLedger state = ledger(server);
        if (state.isCorrupt()) {
            overlay(p, "Mob carrier ledger needs host review; release paused to protect data.");
            return false;
        }
        reconcilePending(p);
        if (!hasSavedEntry(p)) {
            overlay(p, "Previous transfer rolled back; no mob is carried.");
            return false;
        }
        CarriedInfo info = readCarried(p);
        if (info == null) {
            overlay(p, "Saved carrier data needs host review; data preserved.");
            return false;
        }
        if (!PHASE_CARRIED.equals(info.phase())) {
            overlay(p, "Previous carrier transfer is finishing; visit that chunk first.");
            return false;
        }
        GameModes.Mode currentMode = safeCurrentMode(p);
        if (currentMode == null || !isAllowedModeName(info.mode()) || !info.mode().equals(currentMode.name())) {
            overlay(p, "Captured in " + info.mode() + "; switch back to release.");
            return false;
        }
        if (!isSafeSpace(p, level, feet)) {
            if (!quietSpaceFailure) overlay(p, "No safe, clear space there to release " + info.displayName() + ".");
            return false;
        }

        EntityType<?> expectedType = allowedTypeById(info.type());
        if (expectedType == null) {
            overlay(p, "Saved mob type cannot be released; data preserved.");
            return false;
        }
        CompoundTag copy = info.entityTag().copy();
        stripTransientTags(copy);
        if (!info.type().equals(copy.getStringOr("id", ""))) {
            overlay(p, "Saved mob data mismatch; data preserved.");
            return false;
        }

        ProblemReporter.Collector problems = new ProblemReporter.Collector();
        Entity rebuilt = EntityType.loadEntityRecursive(
            TagValueInput.create(problems, level.registryAccess(), copy),
            level,
            EntitySpawnReason.COMMAND,
            e -> e);
        if (rebuilt == null || problems.hasAnyProblems() || rebuilt.getType() != expectedType
            || rebuilt.isVehicle() || rebuilt.isPassenger()
            || rebuilt.entityTags().contains(HELPER_FRIEND_TAG)
            || rebuilt.entityTags().contains(AgentCompanions.TAG)
            || (rebuilt instanceof Leashable leashable && leashable.isLeashed())) {
            overlay(p, "Could not restore " + info.displayName() + "; data preserved.");
            return false;
        }

        UUID sourceUuid = parseUuid(info.sourceUuid());
        UUID freshId;
        do {
            freshId = UUID.randomUUID();
        } while (freshId.equals(sourceUuid) || state.isKnown(freshId) || findAliveEntity(server, freshId) != null);
        rebuilt.setUUID(freshId);
        rebuilt.snapTo(feet.getX() + 0.5, feet.getY(), feet.getZ() + 0.5, p.getYRot(), 0.0F);

        if (!boxClearAndSafe(p, level, rebuilt)) {
            if (!quietSpaceFailure) overlay(p, "Not enough safe room for " + info.displayName() + ".");
            return false;
        }

        // Fence freshId in pendingReleases BEFORE addFreshEntity so another player or restart
        // can never capture/adopt an uncommitted release; entity flushes BEFORE markReleased.
        CompoundTag releasing = GameModes.state(p).getCompoundOrEmpty(STATE_KEY).copy();
        releasing.putString("phase", PHASE_RELEASING);
        releasing.putString("releaseUuid", freshId.toString());
        releasing.putString("releaseDim", level.dimension().identifier().toString());
        releasing.putInt("releaseChunkX", feet.getX() >> 4);
        releasing.putInt("releaseChunkZ", feet.getZ() >> 4);
        recordCooldown(p, server);
        IN_FLIGHT_PLAYERS.add(p.getUUID());
        IN_FLIGHT_RELEASES.add(freshId);
        boolean addAttempted = false;
        boolean releasedCommitted = false;
        try {
            GameModes.state(p).put(STATE_KEY, releasing);
            saveCarrierStateVerified(p, releasing);
            state.markPendingRelease(freshId);
            addAttempted = true;

            if (!level.addFreshEntity(rebuilt)) {
                state.markDiscarded(freshId);
                CompoundTag reverted = releasing.copy();
                reverted.putString("phase", PHASE_CARRIED);
                clearReleaseFields(reverted);
                GameModes.state(p).put(STATE_KEY, reverted);
                PlayerPersistence.save(p);
                overlay(p, "Could not place " + info.displayName() + "; data preserved.");
                return false;
            }

            level.save(null, true, false);
            state.markReleased(freshId);
            releasedCommitted = true;
            GameModes.state(p).remove(STATE_KEY);
            PlayerPersistence.save(p);
        } catch (Throwable t) {
            if (t instanceof MobLanternLedger.PostRenameSyncException) {
                overlay(p, "Carrier ledger sync uncertain; paused safely until server restart.");
                return false;
            }
            boolean postRenameUncertain = false;
            if (!releasedCommitted) {
                if (addAttempted && !rebuilt.isRemoved()) {
                    rebuilt.discard();
                }
                if (addAttempted && !state.isCorrupt()) {
                    try {
                        state.markDiscarded(freshId);
                    } catch (MobLanternLedger.PostRenameSyncException postEx) {
                        t.addSuppressed(postEx);
                        postRenameUncertain = true;
                    } catch (IOException ioEx) {
                        t.addSuppressed(ioEx);
                    }
                }
                if (!postRenameUncertain) {
                    try {
                        CompoundTag reverted = releasing.copy();
                        reverted.putString("phase", PHASE_CARRIED);
                        clearReleaseFields(reverted);
                        GameModes.state(p).put(STATE_KEY, reverted);
                        PlayerPersistence.save(p);
                    } catch (Throwable revertEx) {
                        t.addSuppressed(revertEx);
                    }
                }
            }
            if (t instanceof IOException) {
                overlay(p, postRenameUncertain
                    ? "Carrier ledger sync uncertain; paused safely until server restart."
                    : "Could not save carrier ledger; " + info.displayName() + " stayed in lantern.");
                return false;
            }
            if (t instanceof RuntimeException re) throw re;
            if (t instanceof Error err) throw err;
            throw new IllegalStateException("Unexpected error during MobLantern release", t);
        } finally {
            IN_FLIGHT_RELEASES.remove(freshId);
            IN_FLIGHT_PLAYERS.remove(p.getUUID());
        }

        playEffects(level, rebuilt.position(), 0.95F);
        overlay(p, "Released " + info.displayName());
        return true;
    }

    static int releaseCommand(ServerPlayer p) {
        if (!usable(p)) {
            if (isCurrentPlayer(p)) overlay(p, "Cannot release a mob in this mode.");
            return 0;
        }
        if (!hasSavedEntry(p)) {
            overlay(p, "You are not carrying a mob.");
            return 0;
        }
        ServerLevel level = p.level();
        MinecraftServer server = level.getServer();
        if (server == null || level.noSave() || server.overworld().noSave()) {
            overlay(p, "World saving is disabled right now; mob carrier release is paused.");
            return 0;
        }
        if (isOnCooldown(p, server)) {
            overlay(p, "Wait a moment before using the mob carrier again.");
            return 0;
        }
        if (ledger(server).isCorrupt()) {
            overlay(p, "Mob carrier ledger needs host review; release paused to protect data.");
            return 0;
        }
        reconcilePending(p);
        if (!hasSavedEntry(p)) {
            overlay(p, "Previous transfer rolled back; no mob is carried.");
            return 0;
        }
        CarriedInfo info = readCarried(p);
        if (info == null) {
            overlay(p, "Saved carrier data needs host review; data preserved.");
            return 0;
        }
        if (!PHASE_CARRIED.equals(info.phase())) {
            overlay(p, "Previous carrier transfer is finishing; visit that chunk first.");
            return 0;
        }
        GameModes.Mode currentMode = safeCurrentMode(p);
        if (currentMode == null || !isAllowedModeName(info.mode()) || !info.mode().equals(currentMode.name())) {
            overlay(p, "Captured in " + info.mode() + "; switch back to release.");
            return 0;
        }
        Direction facing = p.getDirection();
        BlockPos base = p.blockPosition();
        BlockPos[] candidates = {
            base.relative(facing, 1),
            base.relative(facing, 2),
            base.relative(facing, 1).above(),
            base.relative(facing, 2).above()
        };
        for (BlockPos candidate : candidates) {
            if (isSafeSpace(p, level, candidate) && releaseAt(p, level, candidate, true)) {
                return 1;
            }
        }
        overlay(p, "No safe, clear space in front of you to release " + info.displayName() + ".");
        return 0;
    }

    static int statusCommand(ServerPlayer p) {
        if (!isCurrentPlayer(p)) return 0;
        reconcilePending(p);
        if (!hasSavedEntry(p)) {
            String msg = "Not carrying a mob • Sneak+use a plain Lantern on a passive mob or your pet.";
            overlay(p, msg);
            p.sendSystemMessage(Component.literal(msg));
            return 1;
        }
        CarriedInfo info = readCarried(p);
        if (info == null) {
            String msg = "Saved carrier data needs host review; existing data was preserved.";
            overlay(p, msg);
            p.sendSystemMessage(Component.literal(msg));
            return 0;
        }
        if (!PHASE_CARRIED.equals(info.phase())) {
            String msg = "Carrier transfer pending (" + info.phase() + ") for " + info.displayName() + "; visit that chunk to reconcile.";
            overlay(p, msg);
            p.sendSystemMessage(Component.literal(clampOverlay(msg)));
            return 1;
        }
        String msg = "Carrying " + info.displayName() + " (" + info.type() + ", " + info.mode() + ") • /carrier release";
        overlay(p, msg);
        p.sendSystemMessage(Component.literal(clampOverlay(msg)));
        return 1;
    }

    private static void playEffects(ServerLevel level, Vec3 pos, float pitch) {
        level.playSound(null, pos.x, pos.y, pos.z, SoundEvents.AMETHYST_BLOCK_CHIME, SoundSource.PLAYERS, 0.9F, pitch);
        level.sendParticles(ParticleTypes.SOUL_FIRE_FLAME, pos.x, pos.y + 0.6, pos.z, 8, 0.25, 0.3, 0.25, 0.02);
        level.sendParticles(ParticleTypes.ENCHANT, pos.x, pos.y + 0.8, pos.z, 10, 0.3, 0.35, 0.3, 0.05);
    }
}
