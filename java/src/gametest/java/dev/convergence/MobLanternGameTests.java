package dev.convergence;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.StringTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.animal.allay.Allay;
import net.minecraft.world.entity.animal.chicken.Chicken;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.entity.animal.equine.AbstractHorse;
import net.minecraft.world.entity.animal.equine.Donkey;
import net.minecraft.world.entity.animal.sheep.Sheep;
import net.minecraft.world.entity.animal.wolf.Wolf;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.trading.ItemCost;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.item.trading.MerchantOffers;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/** Connected native sessions test MobLantern capture, release, eligibility, mode isolation, and NBT safety. */
public class MobLanternGameTests {
    private static final int QUIET = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;
    private static long ticketSequence = 2600L;

    private static final class Scenario extends NativeSessionFixture {
        private final Consumer<Scenario> body;
        private final Map<BlockPos, BlockState> saved = new LinkedHashMap<>();
        private final List<Entity> tracked = new ArrayList<>();
        private final TicketType chunkTicket = new TicketType(++ticketSequence,
            TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION | TicketType.FLAG_KEEP_DIMENSION_ACTIVE);
        private final List<ChunkPos> ticketedChunks = new ArrayList<>();
        private final ServerLevel level;

        Scenario(GameTestHelper c, Consumer<Scenario> body) {
            super(c);
            this.body = body;
            this.level = c.getLevel();
            leaseArea();
        }

        private void leaseArea() {
            BlockPos min = c.absolutePos(new BlockPos(-4, 0, -4));
            BlockPos max = c.absolutePos(new BlockPos(12, 0, 12));
            for (int cx = min.getX() >> 4; cx <= max.getX() >> 4; cx++) {
                for (int cz = min.getZ() >> 4; cz <= max.getZ() >> 4; cz++) {
                    ChunkPos cp = new ChunkPos(cx, cz);
                    level.getChunkSource().addTicketWithRadius(chunkTicket, cp, 1);
                    ticketedChunks.add(cp);
                }
            }
        }

        @Override void start() { body.accept(this); }

        BlockPos pos(int x, int y, int z) { return c.absolutePos(new BlockPos(x, y, z)); }

        BlockPos set(int x, int y, int z, BlockState state) {
            BlockPos p = pos(x, y, z);
            saved.computeIfAbsent(p, level::getBlockState);
            level.setBlock(p, state, Block.UPDATE_CLIENTS);
            return p;
        }

        void buildFlatFloor(int minX, int maxX, int minZ, int maxZ) {
            for (int x = minX; x <= maxX; x++) {
                for (int z = minZ; z <= maxZ; z++) {
                    set(x, 1, z, Blocks.STONE.defaultBlockState());
                    set(x, 2, z, Blocks.AIR.defaultBlockState());
                    set(x, 3, z, Blocks.AIR.defaultBlockState());
                    set(x, 4, z, Blocks.AIR.defaultBlockState());
                }
            }
        }

        ServerPlayer survivor(String name, int x) {
            ServerPlayer p = join(name, x).player;
            p.setGameMode(GameType.SURVIVAL);
            p.getInventory().clearContent();
            p.setShiftKeyDown(true);
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.LANTERN));
            GameModes.state(p).remove(MobLantern.STATE_KEY);
            p.setYRot(0.0F);
            p.setXRot(0.0F);
            return p;
        }

        <T extends Entity> T spawn(T entity, int x, int y, int z) {
            BlockPos at = pos(x, y, z);
            entity.snapTo(at.getX() + 0.5, at.getY(), at.getZ() + 0.5, 0.0F, 0.0F);
            c.assertTrue(level.addFreshEntity(entity), "Test mob spawns in loaded arena");
            tracked.add(entity);
            return entity;
        }

        AABB area() {
            return new AABB(Vec3.atCenterOf(pos(-4, 0, -4)), Vec3.atCenterOf(pos(12, 8, 12)));
        }

        @Override void cleanup() {
            for (Entity e : tracked) {
                if (e != null && !e.isRemoved()) e.discard();
            }
            for (var p : players) {
                if (p.player != null) GameModes.state(p.player).remove(MobLantern.STATE_KEY);
            }
            var entries = new ArrayList<>(saved.entrySet());
            for (int i = entries.size() - 1; i >= 0; i--) {
                level.setBlock(entries.get(i).getKey(), entries.get(i).getValue(), QUIET);
            }
            for (ChunkPos cp : ticketedChunks) {
                level.getChunkSource().removeTicketWithRadius(chunkTicket, cp, 1);
            }
        }
    }

    private static BlockHitResult hitTop(BlockPos pos) {
        return new BlockHitResult(Vec3.atCenterOf(pos).add(0, 0.5, 0), Direction.UP, pos, false);
    }

    @GameTest(maxTicks = 400)
    public void villagerCaptureAndReleasePreservesDataAndAssignsFreshUuid(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> {
            s.buildFlatFloor(-1, 8, -1, 8);
            ServerPlayer p = s.survivor("ml_villager", 2);

            Villager v = EntityTypes.VILLAGER.create(s.level, EntitySpawnReason.COMMAND);
            c.assertTrue(v != null, "Villager created");
            v.setVillagerData(v.getVillagerData().withProfession(s.level.registryAccess(), VillagerProfession.LIBRARIAN));
            v.setVillagerData(v.getVillagerData().withLevel(3));
            v.setVillagerXp(120);
            MerchantOffers offers = new MerchantOffers();
            offers.add(new MerchantOffer(new ItemCost(Items.EMERALD, 3), new ItemStack(Items.BOOK, 1), 12, 10, 0.05F));
            v.setOffers(offers);
            v.setCustomName(Component.literal("Elder Mira"));
            s.spawn(v, 2, 2, 3);
            UUID oldUuid = v.getUUID();

            InteractionResult capResult = MobLantern.useEntity(p, s.level, InteractionHand.MAIN_HAND, v, null);
            c.assertTrue(capResult == InteractionResult.SUCCESS, "Capture handled click");
            c.assertTrue(v.isRemoved(), "Original villager removed after verified capture");
            c.assertValueEqual(s.level.getEntitiesOfClass(Villager.class, s.area()).size(), 0, "Zero villagers remain after capture");

            CompoundTag saved = GameModes.state(p).getCompoundOrEmpty(MobLantern.STATE_KEY);
            c.assertValueEqual(saved.getIntOr("format", -1), 1, "Format version is 1");
            c.assertValueEqual(saved.getStringOr("mode", ""), "SURVIVAL", "Mode recorded as SURVIVAL");
            c.assertValueEqual(saved.getStringOr("type", ""), "minecraft:villager", "Type recorded");
            c.assertValueEqual(saved.getStringOr("displayName", ""), "Elder Mira", "Custom display name recorded");
            CompoundTag tag = saved.getCompoundOrEmpty("entityTag");
            for (String transientKey : List.of("Pos", "Motion", "Rotation", "UUID", "Leash", "Passengers", "FallDistance", "PortalCooldown")) {
                c.assertFalse(tag.contains(transientKey), "Transient field stripped: " + transientKey);
            }
            c.assertValueEqual(MobLantern.statusCommand(p), 1, "/carrier status succeeds");

            MobLantern.resetCooldownForTest(p.getUUID());
            BlockPos floor = s.pos(4, 1, 3);
            InteractionResult relResult = MobLantern.useBlock(p, s.level, InteractionHand.MAIN_HAND, hitTop(floor));
            c.assertTrue(relResult == InteractionResult.SUCCESS, "Release handled click");
            c.assertFalse(GameModes.state(p).contains(MobLantern.STATE_KEY), "Carrier state cleared after successful spawn");

            List<Villager> villagers = s.level.getEntitiesOfClass(Villager.class, s.area());
            c.assertValueEqual(villagers.size(), 1, "Exactly one villager released (zero dupe)");
            Villager rebuilt = villagers.getFirst();
            s.tracked.add(rebuilt);
            c.assertFalse(rebuilt.getUUID().equals(oldUuid), "Released villager receives brand-new UUID");
            c.assertTrue(rebuilt.getVillagerData().profession().is(VillagerProfession.LIBRARIAN), "Profession preserved");
            c.assertValueEqual(rebuilt.getVillagerData().level(), 3, "Level preserved");
            c.assertValueEqual(rebuilt.getVillagerXp(), 120, "XP preserved");
            c.assertValueEqual(rebuilt.getOffers().size(), 1, "Trade offers preserved");
            c.assertTrue(rebuilt.getOffers().getFirst().getResult().is(Items.BOOK), "Trade result preserved");
            c.assertValueEqual(rebuilt.getCustomName() == null ? "" : rebuilt.getCustomName().getString(), "Elder Mira", "Custom name preserved");
            c.assertTrue(p.getMainHandItem().is(Items.LANTERN), "Lantern is not consumed");

            // Also verify capture + release via /carrier release command.
            p.connection.teleport(rebuilt.getX(), rebuilt.getY(), rebuilt.getZ() - 1.5, 0.0F, 0.0F);
            MobLantern.resetCooldownForTest(p.getUUID());
            c.assertTrue(MobLantern.capture(p, rebuilt), "Second capture succeeds");
            UUID secondOldUuid = rebuilt.getUUID();
            MobLantern.resetCooldownForTest(p.getUUID());
            s.level.getServer().getCommands().performPrefixedCommand(p.createCommandSourceStack(), "carrier release");
            c.assertFalse(GameModes.state(p).contains(MobLantern.STATE_KEY), "/carrier release cleared carrier state");
            List<Villager> afterCmd = s.level.getEntitiesOfClass(Villager.class, s.area());
            c.assertValueEqual(afterCmd.size(), 1, "Exactly one villager exists after /carrier release");
            s.tracked.add(afterCmd.getFirst());
            c.assertFalse(afterCmd.getFirst().getUUID().equals(secondOldUuid), "/carrier release assigns a fresh UUID");
            c.assertFalse(afterCmd.getFirst().getUUID().equals(oldUuid), "Recapture-release assigns UUID distinct from original");
            s.succeed();
        }));
    }

    @GameTest(maxTicks = 400)
    public void ownWolfCaptureReleaseAndOtherPlayersWolfRefused(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> {
            s.buildFlatFloor(-1, 8, -1, 8);
            ServerPlayer owner = s.survivor("ml_owner", 2);
            ServerPlayer other = s.survivor("ml_other", 4);

            Wolf wolf = EntityTypes.WOLF.create(s.level, EntitySpawnReason.COMMAND);
            c.assertTrue(wolf != null, "Wolf created");
            wolf.tame(owner);
            s.spawn(wolf, 3, 2, 3);
            UUID originalUuid = wolf.getUUID();

            // Other player must be refused.
            c.assertFalse(MobLantern.capture(other, wolf), "Another player cannot steal a tamed wolf");
            c.assertFalse(wolf.isRemoved(), "Wolf remains untouched after theft attempt");
            c.assertFalse(GameModes.state(other).contains(MobLantern.STATE_KEY), "Thief stores nothing");

            // Owner can capture and release own wolf.
            c.assertTrue(MobLantern.capture(owner, wolf), "Owner captures own wolf");
            c.assertTrue(wolf.isRemoved(), "Original wolf removed");
            MobLantern.resetCooldownForTest(owner.getUUID());
            c.assertValueEqual(MobLantern.releaseCommand(owner), 1, "Owner releases wolf via /carrier release");
            List<Wolf> wolves = s.level.getEntitiesOfClass(Wolf.class, s.area());
            c.assertValueEqual(wolves.size(), 1, "Exactly one wolf present after release");
            Wolf released = wolves.getFirst();
            s.tracked.add(released);
            c.assertFalse(released.getUUID().equals(originalUuid), "Released wolf has fresh UUID");
            c.assertTrue(released.isTame() && released.isOwnedBy(owner), "Ownership preserved for owner");
            s.succeed();
        }));
    }

    @GameTest(maxTicks = 400)
    public void refusesHostileChestedPassengerLeashedAllayAndHelpers(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> {
            s.buildFlatFloor(-1, 8, -1, 8);
            ServerPlayer p = s.survivor("ml_refuse", 2);

            // 1. Hostile mob (Zombie)
            Zombie zombie = s.spawn(EntityTypes.ZOMBIE.create(s.level, EntitySpawnReason.COMMAND), 2, 2, 3);
            c.assertFalse(MobLantern.capture(p, zombie), "Hostile Zombie refused");
            c.assertFalse(zombie.isRemoved(), "Zombie untouched");

            // 2. Chested Donkey carrying an item
            Donkey donkey = s.spawn(EntityTypes.DONKEY.create(s.level, EntitySpawnReason.COMMAND), 3, 2, 3);
            donkey.setTamed(true);
            c.assertTrue(donkey.getSlot(AbstractHorse.CHEST_SLOT_OFFSET).set(new ItemStack(Items.CHEST)), "Chest equipped on donkey");
            c.assertTrue(donkey.hasChest(), "Donkey reports chest");
            c.assertTrue(donkey.getSlot(AbstractHorse.INVENTORY_SLOT_OFFSET).set(new ItemStack(Items.GOLD_INGOT, 5)), "Item placed in donkey chest");
            c.assertFalse(MobLantern.capture(p, donkey), "Chested donkey with item refused");
            c.assertFalse(donkey.isRemoved(), "Donkey untouched");
            c.assertTrue(donkey.getSlot(AbstractHorse.INVENTORY_SLOT_OFFSET).get().is(Items.GOLD_INGOT), "Donkey chest item intact");

            // 3. Vehicle with passenger + passenger itself
            Cow carrierCow = s.spawn(EntityTypes.COW.create(s.level, EntitySpawnReason.COMMAND), 2, 2, 4);
            Chicken rider = s.spawn(EntityTypes.CHICKEN.create(s.level, EntitySpawnReason.COMMAND), 2, 3, 4);
            c.assertTrue(rider.startRiding(carrierCow, true, false), "Chicken mounts cow");
            c.assertFalse(MobLantern.capture(p, carrierCow), "Entity with passenger refused");
            c.assertFalse(MobLantern.capture(p, rider), "Passenger entity refused");
            rider.stopRiding();

            // 4. Leashed passive mob
            Sheep sheep = s.spawn(EntityTypes.SHEEP.create(s.level, EntitySpawnReason.COMMAND), 3, 2, 4);
            sheep.setLeashedTo(p, true);
            c.assertTrue(sheep.isLeashed(), "Sheep is leashed");
            c.assertFalse(MobLantern.capture(p, sheep), "Leashed sheep refused");
            sheep.dropLeash();

            // 5. Allay holding an item
            Allay allay = s.spawn(EntityTypes.ALLAY.create(s.level, EntitySpawnReason.COMMAND), 1, 2, 3);
            allay.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.DIAMOND));
            c.assertFalse(MobLantern.capture(p, allay), "Allay holding item refused");

            // 6. AgentCompanions helper tags (both convergence_friend and infinity_agent)
            Cow friend = s.spawn(EntityTypes.COW.create(s.level, EntitySpawnReason.COMMAND), 1, 2, 4);
            friend.addTag("convergence_friend");
            c.assertFalse(MobLantern.capture(p, friend), "convergence_friend helper refused");

            Cow agent = s.spawn(EntityTypes.COW.create(s.level, EntitySpawnReason.COMMAND), 1, 2, 2);
            agent.addTag(AgentCompanions.TAG);
            c.assertFalse(MobLantern.capture(p, agent), "infinity_agent helper refused");

            c.assertFalse(GameModes.state(p).contains(MobLantern.STATE_KEY), "No refused mob stored");
            s.succeed();
        }));
    }

    @GameTest(maxTicks = 400)
    public void modeIsolationAdventureStaleNoteBlockAndMaxOne(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> {
            s.buildFlatFloor(-1, 8, -1, 8);
            ServerPlayer p = s.survivor("ml_modes", 2);

            Sheep first = s.spawn(EntityTypes.SHEEP.create(s.level, EntitySpawnReason.COMMAND), 2, 2, 3);
            Cow second = s.spawn(EntityTypes.COW.create(s.level, EntitySpawnReason.COMMAND), 3, 2, 3);

            // Oversized and renamed lantern rejected before capture.
            ItemStack oversized = new ItemStack(Items.LANTERN, 65);
            p.setItemInHand(InteractionHand.MAIN_HAND, oversized);
            c.assertFalse(MobLantern.isPlainLantern(oversized), "Oversized lantern stack rejected");
            c.assertFalse(MobLantern.capture(p, first), "Capture with oversized lantern refused");

            ItemStack renamed = new ItemStack(Items.LANTERN);
            renamed.set(DataComponents.CUSTOM_NAME, Component.literal("Magic Lamp"));
            p.setItemInHand(InteractionHand.MAIN_HAND, renamed);
            c.assertFalse(MobLantern.capture(p, first), "Capture with renamed lantern refused");

            // Restore plain lantern and capture first mob.
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.LANTERN));
            c.assertTrue(MobLantern.capture(p, first), "First sheep captured in Survival");

            // Max-1-mob already-carrying refusal.
            c.assertFalse(MobLantern.capture(p, second), "Cannot capture a second mob while carrying one");
            c.assertFalse(second.isRemoved(), "Second cow untouched");
            c.assertValueEqual(MobLantern.readCarried(p).type(), "minecraft:sheep", "Carried mob remains the sheep");

            // Note Block passthrough (never steals CanonLanterns interaction).
            BlockPos noteBlock = s.set(4, 2, 2, Blocks.NOTE_BLOCK.defaultBlockState());
            InteractionResult noteResult = MobLantern.useBlock(p, s.level, InteractionHand.MAIN_HAND, hitTop(noteBlock));
            c.assertTrue(noteResult == InteractionResult.PASS, "Note block passes through to CanonLanterns");
            c.assertTrue(GameModes.state(p).contains(MobLantern.STATE_KEY), "Carried mob untouched after note block click");

            // Mode-isolation refusal: spoof active mode to CREATIVE and HARDCORE.
            CompoundTag root = GameModes.state(p);
            String originalActive = root.getStringOr("active", "SURVIVAL");
            try {
                for (String wrongMode : List.of("CREATIVE", "HARDCORE")) {
                    root.putString("active", wrongMode);
                    c.assertFalse(MobLantern.releaseAt(p, s.level, s.pos(4, 2, 3)), "Release refused in " + wrongMode);
                    c.assertValueEqual(MobLantern.releaseCommand(p), 0, "/carrier release refused in " + wrongMode);
                    c.assertTrue(GameModes.state(p).contains(MobLantern.STATE_KEY), "Carried mob preserved across " + wrongMode + " refusal");
                }
            } finally {
                root.putString("active", originalActive);
            }

            // Adventure mode refusal.
            p.setGameMode(GameType.ADVENTURE);
            c.assertFalse(MobLantern.releaseAt(p, s.level, s.pos(4, 2, 3)), "Adventure release refused");
            c.assertValueEqual(MobLantern.releaseCommand(p), 0, "Adventure /carrier release refused");
            c.assertTrue(MobLantern.useBlock(p, s.level, InteractionHand.MAIN_HAND, hitTop(s.pos(4, 1, 3))) == InteractionResult.PASS,
                "Adventure useBlock passes cleanly");
            p.setGameMode(GameType.SURVIVAL);

            // Stale player refusal.
            ServerPlayer stale = new ServerPlayer(s.server, s.level, p.getGameProfile(), p.clientInformation());
            c.assertFalse(MobLantern.capture(stale, second), "Stale player cannot capture");
            c.assertFalse(MobLantern.releaseAt(stale, s.level, s.pos(4, 2, 3)), "Stale player cannot release");
            c.assertValueEqual(MobLantern.releaseCommand(stale), 0, "Stale player cannot run /carrier release");
            s.succeed();
        }));
    }

    @GameTest(maxTicks = 400)
    public void persistenceHazardRefusalSanitizationAndFutureFormat(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> {
            s.buildFlatFloor(-1, 8, -1, 8);
            NativeSessionFixture.Joined joined = s.join("ml_persist", 2);
            ServerPlayer p = joined.player;
            p.setGameMode(GameType.SURVIVAL);
            p.setShiftKeyDown(true);
            p.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.LANTERN));

            // Sanitize hostile name with formatting, C0 control, bidi override, zero-width, and excess length.
            String dirtyName = "§c§l\u0007\u202E\u200B" + "Betsy".repeat(40);
            Cow cow = s.spawn(EntityTypes.COW.create(s.level, EntitySpawnReason.COMMAND), 2, 2, 3);
            cow.setCustomName(Component.literal(dirtyName));
            c.assertTrue(MobLantern.capture(p, cow), "Cow with dirty name captured");

            MobLantern.CarriedInfo info = MobLantern.readCarried(p);
            c.assertTrue(info != null, "Carried info readable");
            c.assertFalse(info.displayName().contains("§"), "Formatting codes stripped");
            c.assertFalse(info.displayName().contains("\u0007"), "C0 control chars stripped");
            c.assertFalse(info.displayName().contains("\u202E"), "Bidi override stripped");
            c.assertFalse(info.displayName().contains("\u200B"), "Zero-width chars stripped");
            c.assertTrue(info.displayName().codePointCount(0, info.displayName().length()) <= MobLantern.MAX_DISPLAY_NAME,
                "Display name capped at 28 code points");
            String clamped = MobLantern.clampOverlay("X".repeat(250));
            c.assertTrue(clamped.codePointCount(0, clamped.length()) <= MobLantern.MAX_OVERLAY_LENGTH,
                "Action-bar overlay capped at 120 code points");

            // Verify persistence to disk directly.
            ServerPlayer diskCopy = new CommonsGameTests().reloadDisk(p);
            MobLantern.CarriedInfo diskInfo = MobLantern.readCarried(diskCopy);
            c.assertTrue(diskInfo != null && diskInfo.type().equals("minecraft:cow"), "Carried mob persisted to disk");

            // Full native disconnect + reconnect keeps carried mob intact.
            s.reconnect(joined, reconnected -> {
                ServerPlayer rp = reconnected.player;
                rp.setGameMode(GameType.SURVIVAL);
                rp.setShiftKeyDown(true);
                rp.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.LANTERN));
                c.assertTrue(MobLantern.readCarried(rp) != null, "Carried mob survived full reconnect");

                // Obstructed release (solid stone) refuses and preserves mob.
                BlockPos wall = s.set(4, 2, 3, Blocks.STONE.defaultBlockState());
                c.assertFalse(MobLantern.releaseAt(rp, s.level, wall), "Obstructed release refused");
                c.assertTrue(MobLantern.readCarried(rp) != null, "Mob preserved after obstructed release");

                // Lava floor release refuses and preserves mob.
                s.set(5, 1, 3, Blocks.LAVA.defaultBlockState());
                c.assertFalse(MobLantern.releaseAt(rp, s.level, s.pos(5, 2, 3)), "Lava floor release refused");
                c.assertTrue(MobLantern.readCarried(rp) != null, "Mob preserved after lava refusal");

                // Safe release succeeds with zero dupe/loss.
                c.assertTrue(MobLantern.releaseAt(rp, s.level, s.pos(6, 2, 3)), "Safe release succeeds");
                c.assertFalse(GameModes.state(rp).contains(MobLantern.STATE_KEY), "Cleared after safe release");
                List<Cow> cows = s.level.getEntitiesOfClass(Cow.class, s.area());
                c.assertValueEqual(cows.size(), 1, "Exactly one cow exists after safe release");
                s.tracked.add(cows.getFirst());

                // Unknown future format NBT must be preserved untouched.
                CompoundTag future = new CompoundTag();
                future.putInt("format", 99);
                future.putString("futureKey", "keep_me");
                GameModes.state(rp).put(MobLantern.STATE_KEY, future);

                c.assertFalse(MobLantern.writable(rp), "Future format is not writable");
                c.assertFalse(MobLantern.capture(rp, cows.getFirst()), "Capture refuses to overwrite future format");
                c.assertFalse(MobLantern.releaseAt(rp, s.level, s.pos(6, 2, 4)), "Release refuses future format");
                c.assertValueEqual(MobLantern.releaseCommand(rp), 0, "/carrier release refuses future format");
                c.assertValueEqual(MobLantern.statusCommand(rp), 0, "/carrier status reports review needed for future format");
                CompoundTag afterFuture = GameModes.state(rp).getCompoundOrEmpty(MobLantern.STATE_KEY);
                c.assertValueEqual(afterFuture.getIntOr("format", -1), 99, "Future format int preserved");
                c.assertValueEqual(afterFuture.getStringOr("futureKey", ""), "keep_me", "Future key preserved");
                s.succeed();
            });
        }));
    }

    @GameTest(maxTicks = 400)
    public void r11LedgerMigrationWindowsCheckAndVerifiedPlayerSave(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> {
            // (a) Windows os.name normalization checks.
            c.assertTrue(MobLantern.MobLanternLedger.isWindowsOsName("Windows 11"), "Windows 11 detected");
            c.assertTrue(MobLantern.MobLanternLedger.isWindowsOsName("Windows Server 2025"), "Windows Server 2025 detected");
            c.assertTrue(MobLantern.MobLanternLedger.isWindowsOsName("windows"), "lowercase windows detected");
            c.assertFalse(MobLantern.MobLanternLedger.isWindowsOsName("Darwin"), "Darwin is not Windows");
            c.assertFalse(MobLantern.MobLanternLedger.isWindowsOsName("Mac OS X"), "Mac OS X is not Windows");
            c.assertFalse(MobLantern.MobLanternLedger.isWindowsOsName("Linux"), "Linux is not Windows");
            c.assertFalse(MobLantern.MobLanternLedger.isWindowsOsName(null), "null os.name is not Windows");

            // (b) Legacy migration from MC 26.1+ overworld dimension path + .migrated fail-closed marker.
            Path tmpWorld = null;
            try {
                tmpWorld = Files.createTempDirectory("mob-lantern-r11-");
                Path legacyDat = tmpWorld.resolve("dimensions").resolve("minecraft").resolve("overworld")
                    .resolve("data").resolve("convergence").resolve("mob_lantern_ledger.dat");
                Files.createDirectories(legacyDat.getParent());
                UUID dId = UUID.randomUUID();
                UUID rId = UUID.randomUUID();
                UUID pId = UUID.randomUUID();
                CompoundTag data = new CompoundTag();
                data.putInt("format", 1);
                ListTag dList = new ListTag();
                dList.add(StringTag.valueOf(dId.toString()));
                ListTag rList = new ListTag();
                rList.add(StringTag.valueOf(rId.toString()));
                ListTag pList = new ListTag();
                pList.add(StringTag.valueOf(pId.toString()));
                data.put("discarded", dList);
                data.put("released", rList);
                data.put("pendingReleases", pList);
                CompoundTag root = new CompoundTag();
                root.put("data", data);
                NbtIo.writeCompressed(root, legacyDat);

                Path jsonFile = tmpWorld.resolve("data").resolve(MobLantern.LEDGER_FILE);
                Path markerFile = tmpWorld.resolve("data").resolve(MobLantern.LEDGER_MIGRATED_FILE);
                MobLantern.MobLanternLedger migrated = MobLantern.MobLanternLedger.load(jsonFile, tmpWorld);
                c.assertFalse(migrated.isCorrupt(), "Legacy overworld ledger migrates cleanly");
                c.assertTrue(migrated.isDiscarded(dId), "Migrated discarded UUID retained");
                c.assertTrue(migrated.isReleased(rId), "Migrated released UUID retained");
                c.assertTrue(migrated.isPendingRelease(pId), "Migrated pendingRelease UUID retained");
                c.assertTrue(Files.isRegularFile(legacyDat), "Legacy .dat preserved after migration");
                c.assertTrue(Files.isRegularFile(jsonFile), "JSON ledger written");
                c.assertTrue(Files.isRegularFile(markerFile), ".migrated marker written");

                // Deleting ONLY .migrated (keeping valid JSON) must repair .migrated on next load.
                Files.delete(markerFile);
                MobLantern.MobLanternLedger repaired = MobLantern.MobLanternLedger.load(jsonFile, tmpWorld);
                c.assertFalse(repaired.isCorrupt(), "Existing JSON without .migrated loads and repairs marker");
                c.assertTrue(Files.isRegularFile(markerFile), ".migrated marker repaired on existing-JSON load");

                // Deleting JSON while .migrated exists must fail closed (never re-import stale .dat).
                Files.delete(jsonFile);
                MobLantern.MobLanternLedger missingAfterMigrate = MobLantern.MobLanternLedger.load(jsonFile, tmpWorld);
                c.assertTrue(missingAfterMigrate.isCorrupt(), "Deleted JSON with .migrated marker fails closed");

                // Dual-legacy conflict: pendingReleases(X) in root + released(X) in overworld -> released wins.
                Path tmpDual = Files.createTempDirectory("mob-lantern-r12-dual-");
                try {
                    UUID conflictId = UUID.randomUUID();
                    Path rootLegacy = tmpDual.resolve("data").resolve("convergence").resolve("mob_lantern_ledger.dat");
                    Path owLegacy = tmpDual.resolve("dimensions").resolve("minecraft").resolve("overworld")
                        .resolve("data").resolve("convergence").resolve("mob_lantern_ledger.dat");
                    Files.createDirectories(rootLegacy.getParent());
                    Files.createDirectories(owLegacy.getParent());
                    CompoundTag rData = new CompoundTag();
                    rData.putInt("format", 1);
                    ListTag rPending = new ListTag();
                    rPending.add(StringTag.valueOf(conflictId.toString()));
                    rData.put("discarded", new ListTag());
                    rData.put("released", new ListTag());
                    rData.put("pendingReleases", rPending);
                    CompoundTag rRoot = new CompoundTag();
                    rRoot.put("data", rData);
                    NbtIo.writeCompressed(rRoot, rootLegacy);

                    CompoundTag oData = new CompoundTag();
                    oData.putInt("format", 1);
                    ListTag oReleased = new ListTag();
                    oReleased.add(StringTag.valueOf(conflictId.toString()));
                    oData.put("discarded", new ListTag());
                    oData.put("released", oReleased);
                    oData.put("pendingReleases", new ListTag());
                    CompoundTag oRoot = new CompoundTag();
                    oRoot.put("data", oData);
                    NbtIo.writeCompressed(oRoot, owLegacy);

                    Path json2 = tmpDual.resolve("data").resolve(MobLantern.LEDGER_FILE);
                    MobLantern.MobLanternLedger merged = MobLantern.MobLanternLedger.load(json2, tmpDual);
                    c.assertFalse(merged.isCorrupt(), "Dual-legacy merge succeeds cleanly");
                    c.assertTrue(merged.isReleased(conflictId), "Released status preserved on dual-legacy conflict");
                    c.assertFalse(merged.isPendingRelease(conflictId), "Conflicting pendingRelease cleared by released");
                } finally {
                    try (var walk = Files.walk(tmpDual)) {
                        walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                            try { Files.deleteIfExists(path); } catch (IOException ignored) {}
                        });
                    } catch (IOException ignored) {}
                }

                // Ancestor-symlink check: symlinked data/convergence under worldRoot fails closed.
                Path tmpSym = Files.createTempDirectory("mob-lantern-r12-sym-");
                Path tmpExt = Files.createTempDirectory("mob-lantern-r12-ext-");
                try {
                    Path extDat = tmpExt.resolve("mob_lantern_ledger.dat");
                    CompoundTag eData = new CompoundTag();
                    eData.putInt("format", 1);
                    eData.put("discarded", new ListTag());
                    eData.put("released", new ListTag());
                    eData.put("pendingReleases", new ListTag());
                    CompoundTag eRoot = new CompoundTag();
                    eRoot.put("data", eData);
                    NbtIo.writeCompressed(eRoot, extDat);

                    Path owDataDir = tmpSym.resolve("dimensions").resolve("minecraft").resolve("overworld").resolve("data");
                    Files.createDirectories(owDataDir);
                    Files.createSymbolicLink(owDataDir.resolve("convergence"), tmpExt);
                    Path json3 = tmpSym.resolve("data").resolve(MobLantern.LEDGER_FILE);
                    MobLantern.MobLanternLedger symResult = MobLantern.MobLanternLedger.load(json3, tmpSym);
                    c.assertTrue(symResult.isCorrupt(), "Ancestor symlink under worldRoot fails closed");
                } finally {
                    for (Path dir : List.of(tmpSym, tmpExt)) {
                        try (var walk = Files.walk(dir)) {
                            walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                                try { Files.deleteIfExists(path); } catch (IOException ignored) {}
                            });
                        } catch (IOException ignored) {}
                    }
                }
            } catch (IOException ex) {
                throw new AssertionError("Failed R11/R12 ledger migration test", ex);
            } finally {
                if (tmpWorld != null) {
                    try (var walk = Files.walk(tmpWorld)) {
                        walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                            try { Files.deleteIfExists(path); } catch (IOException ignored) {}
                        });
                    } catch (IOException ignored) {}
                }
            }

            // (c) saveCarrierStateVerified succeeds on real save, and silent player-save failure aborts capture before markDiscarded.
            ServerPlayer p = s.survivor("ml_r11save", 2);
            CompoundTag expected = new CompoundTag();
            expected.putInt("format", 1);
            expected.putString("phase", MobLantern.PHASE_CARRIED);
            expected.putString("mode", "SURVIVAL");
            expected.putString("type", "minecraft:cow");
            expected.putString("displayName", "TestCow");
            CompoundTag entityTag = new CompoundTag();
            entityTag.putString("id", "minecraft:cow");
            expected.put("entityTag", entityTag);
            GameModes.state(p).put(MobLantern.STATE_KEY, expected.copy());
            try {
                MobLantern.saveCarrierStateVerified(p, expected);
            } catch (IOException ex) {
                throw new AssertionError("saveCarrierStateVerified should succeed for writable player .dat", ex);
            }

            // Clear carrier state on disk, then simulate silent vanilla player-save failure during capture().
            GameModes.state(p).remove(MobLantern.STATE_KEY);
            PlayerPersistence.save(p);
            s.buildFlatFloor(0, 6, 0, 6);
            Cow cow = EntityTypes.COW.create(s.level, EntitySpawnReason.COMMAND);
            c.assertTrue(cow != null, "Cow created for silent save failure test");
            s.spawn(cow, 2, 2, 3);
            MobLantern.resetCooldownForTest(p.getUUID());
            var originalSaver = MobLantern.playerSaver;
            boolean captured;
            try {
                MobLantern.playerSaver = ignored -> {};
                captured = MobLantern.capture(p, cow);
            } finally {
                MobLantern.playerSaver = originalSaver;
            }
            c.assertFalse(captured, "Capture aborts when player save silently fails to persist carrier");
            c.assertTrue(cow.isAlive() && !cow.isRemoved(), "Cow remains alive after silent player save failure");
            c.assertFalse(MobLantern.ledgerForTest(s.level.getServer()).isDiscarded(cow.getUUID()),
                "Ledger does not mark cow discarded when player save fails");
            c.assertFalse(GameModes.state(p).contains(MobLantern.STATE_KEY),
                "In-memory carrier state rolled back after silent player save failure");
            s.succeed();
        }));
    }
}
