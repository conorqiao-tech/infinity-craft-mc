package dev.convergence;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import dev.convergence.NativeSessionFixture.Joined;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundClientCommandPacket;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/** Native connected-session tests for SoulGraves capture, reclaim, protection, exclusions, and persistence. */
public class SoulGravesGameTests {
    private static long ticketSequence = 2100L;
    private static final int QUIET = Block.UPDATE_CLIENTS
        | Block.UPDATE_KNOWN_SHAPE
        | Block.UPDATE_SUPPRESS_DROPS
        | Block.UPDATE_SKIP_BLOCK_ENTITY_SIDEEFFECTS;

    private static final class Scenario extends NativeSessionFixture {
        private final Consumer<Scenario> body;
        private final Map<BlockPos, BlockState> savedBlocks = new HashMap<>();
        private final Set<UUID> preExistingDrops = new HashSet<>();
        private final List<Runnable> undo = new ArrayList<>();
        private final TicketType ticket = new TicketType(++ticketSequence,
            TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION | TicketType.FLAG_KEEP_DIMENSION_ACTIVE);
        private final List<ChunkPos> ticketedChunks = new ArrayList<>();
        private final boolean originalKeepInventory;

        Scenario(GameTestHelper c, Consumer<Scenario> body) {
            super(c);
            this.body = body;
            ServerLevel level = c.getLevel();
            this.originalKeepInventory = level.getGameRules().get(GameRules.KEEP_INVENTORY);
            for (ItemEntity entity : level.getEntitiesOfClass(ItemEntity.class, area())) {
                preExistingDrops.add(entity.getUUID());
            }
            BlockPos base = c.absolutePos(new BlockPos(4, 2, 2));
            ChunkPos chunk = new ChunkPos(base.getX() >> 4, base.getZ() >> 4);
            ticketedChunks.add(chunk);
            level.getChunkSource().addTicketWithRadius(ticket, chunk, 1);
        }

        @Override void start() {
            body.accept(this);
        }

        AABB area() {
            return new AABB(
                Vec3.atCenterOf(c.absolutePos(new BlockPos(-4, -2, -4))),
                Vec3.atCenterOf(c.absolutePos(new BlockPos(16, 10, 14))));
        }

        void saveAndSet(BlockPos pos, BlockState state) {
            ServerLevel level = c.getLevel();
            savedBlocks.computeIfAbsent(pos.immutable(), level::getBlockState);
            level.setBlock(pos, state, Block.UPDATE_ALL);
        }

        void trackPos(BlockPos pos) {
            ServerLevel level = c.getLevel();
            savedBlocks.computeIfAbsent(pos.immutable(), level::getBlockState);
        }

        void onClose(Runnable action) {
            undo.add(action);
        }

        Joined survival(String name, int x) {
            Joined joined = join(name, x);
            ServerPlayer p = joined.player;
            p.setGameMode(GameType.SURVIVAL);
            GameModes.state(p).putString("active", GameModes.Mode.SURVIVAL.name());
            p.getInventory().clearContent();
            p.setShiftKeyDown(false);
            p.setPermanentlyInvulnerable(false);
            p.setHealth(p.getMaxHealth());
            BlockPos feet = c.absolutePos(new BlockPos(x, 2, 2));
            trackPos(feet);
            trackPos(feet.below());
            saveAndSet(feet.below(), Blocks.STONE.defaultBlockState());
            saveAndSet(feet, Blocks.AIR.defaultBlockState());
            saveAndSet(feet.above(), Blocks.AIR.defaultBlockState());
            p.connection.teleport(feet.getX() + 0.5, feet.getY(), feet.getZ() + 0.5, 0.0F, 0.0F);
            joined.drain();
            return joined;
        }

        void lethalHit(ServerPlayer p, boolean bypassInvulnerability) {
            ServerLevel level = c.getLevel();
            p.setPermanentlyInvulnerable(false);
            var source = bypassInvulnerability ? level.damageSources().genericKill() : level.damageSources().generic();
            p.hurtServer(level, source, 1000.0F);
        }

        ServerPlayer respawn(Joined joined, BlockPos feet) {
            ServerPlayer old = joined.player;
            old.connection.handleClientCommand(
                new ServerboundClientCommandPacket(ServerboundClientCommandPacket.Action.PERFORM_RESPAWN));
            ServerPlayer fresh = old.connection.player;
            c.assertTrue(fresh != null && fresh != old, "Native respawn replaces the dead player");
            joined.player = fresh;
            fresh.setGameMode(GameType.SURVIVAL);
            fresh.setPermanentlyInvulnerable(false);
            fresh.setHealth(fresh.getMaxHealth());
            fresh.connection.teleport(feet.getX() + 0.5, feet.getY(), feet.getZ() + 0.5, 0.0F, 0.0F);
            joined.drain();
            return fresh;
        }

        List<ItemEntity> newDrops() {
            return c.getLevel().getEntitiesOfClass(ItemEntity.class, area(), e -> !preExistingDrops.contains(e.getUUID()));
        }

        List<ItemEntity> newDropsOf(Item item) {
            return c.getLevel().getEntitiesOfClass(ItemEntity.class, area(),
                e -> !preExistingDrops.contains(e.getUUID()) && e.getItem().is(item));
        }

        void clearNewDrops() {
            for (ItemEntity e : newDrops()) e.discard();
        }

        int countItem(ServerPlayer p, Item item) {
            int total = 0;
            for (int slot = 0; slot < p.getInventory().getContainerSize(); slot++) {
                ItemStack stack = p.getInventory().getItem(slot);
                if (stack.is(item)) total += stack.getCount();
            }
            return total;
        }

        void runCommand(ServerPlayer p, String command) {
            server.getCommands().performPrefixedCommand(p.createCommandSourceStack(), command);
        }

        @Override void cleanup() {
            ServerLevel level = c.getLevel();
            level.getGameRules().set(GameRules.KEEP_INVENTORY, originalKeepInventory, server);
            for (int i = undo.size() - 1; i >= 0; i--) {
                undo.get(i).run();
            }
            SoulGraves.clearInMemory();
            for (var entry : savedBlocks.entrySet()) {
                level.setBlock(entry.getKey(), entry.getValue(), QUIET);
            }
            clearNewDrops();
            for (ChunkPos chunk : ticketedChunks) {
                level.getChunkSource().removeTicketWithRadius(ticket, chunk, 1);
            }
        }
    }

    @GameTest(maxTicks = 400)
    public void survivalDeathSealsInventoryAndRespectsTotem(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> {
            ServerLevel level = c.getLevel();
            level.getGameRules().set(GameRules.KEEP_INVENTORY, false, s.server);
            Joined owner = s.survival("sg_seal", 2);
            ServerPlayer p = owner.player;
            BlockPos deathPos = p.blockPosition().immutable();
            s.trackPos(deathPos);

            // 1. Totem of Undying must save the player and NEVER create a Soul Grave.
            p.getInventory().setItem(0, new ItemStack(Items.DIAMOND, 5));
            p.setItemSlot(EquipmentSlot.OFFHAND, new ItemStack(Items.TOTEM_OF_UNDYING));
            s.lethalHit(p, false);
            c.assertTrue(p.isAlive(), "Totem of Undying saves player from lethal damage");
            c.assertTrue(s.countItem(p, Items.TOTEM_OF_UNDYING) == 0, "Totem of Undying was consumed");
            c.assertTrue(SoulGraves.readGraves(p).isEmpty(), "Totem save must not create a Soul Grave");
            c.assertTrue(s.countItem(p, Items.DIAMOND) == 5, "Diamonds remain in inventory after Totem save");
            c.assertTrue(!level.getBlockState(deathPos).is(Blocks.SOUL_LANTERN), "No Soul Lantern placed on Totem save");

            // 2. After post-totem immunity expires, real lethal death with main, armor, offhand, navigator, and Vanishing Curse items.
            s.later(25, () -> {
                p.removeAllEffects();
                p.getInventory().clearContent();
                ItemStack renamedPick = new ItemStack(Items.DIAMOND_PICKAXE);
                renamedPick.set(DataComponents.CUSTOM_NAME, Component.literal("GravePick"));
                p.getInventory().setItem(0, renamedPick);
                p.getInventory().setItem(1, new ItemStack(Items.EMERALD, 12));
                p.getInventory().setItem(2, ServerMenu.navigator(p));

                ItemStack vanishingSword = new ItemStack(Items.IRON_SWORD);
                var vanishing = level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT)
                    .getOrThrow(Enchantments.VANISHING_CURSE);
                vanishingSword.enchant(vanishing, 1);
                p.getInventory().setItem(3, vanishingSword);

                p.setItemSlot(EquipmentSlot.CHEST, new ItemStack(Items.IRON_CHESTPLATE));
                p.setItemSlot(EquipmentSlot.OFFHAND, new ItemStack(Items.SHIELD));

                s.lethalHit(p, true);
                c.assertTrue(!p.isAlive(), "Second lethal hit killed the player");

                List<SoulGraves.GraveMeta> graves = SoulGraves.readGraves(p);
                c.assertTrue(graves.size() == 1, "Exactly one Soul Grave created on Survival death");
                SoulGraves.GraveMeta grave = graves.getFirst();
                c.assertTrue(grave.markerPlaced(), "Standing Soul Lantern marker placed on safe stone floor");
                BlockState markerState = level.getBlockState(grave.pos());
                c.assertTrue(markerState.is(Blocks.SOUL_LANTERN), "Marker block is SOUL_LANTERN");
                c.assertTrue(!markerState.getValue(LanternBlock.HANGING), "Marker Soul Lantern is standing (hanging=false)");
                c.assertTrue(SoulGraves.isProtectedMarker(level, grave.pos()), "Marker position registered in active index");

                // Zero captured items dropped on the ground; vanishing sword vanished; navigator excluded.
                c.assertTrue(s.newDropsOf(Items.DIAMOND_PICKAXE).isEmpty(), "Pickaxe sealed, not dropped");
                c.assertTrue(s.newDropsOf(Items.EMERALD).isEmpty(), "Emeralds sealed, not dropped");
                c.assertTrue(s.newDropsOf(Items.IRON_CHESTPLATE).isEmpty(), "Armor sealed, not dropped");
                c.assertTrue(s.newDropsOf(Items.SHIELD).isEmpty(), "Offhand shield sealed, not dropped");
                c.assertTrue(s.newDropsOf(Items.IRON_SWORD).isEmpty(), "Vanishing-curse sword never dropped");
                c.assertTrue(s.newDropsOf(Items.RECOVERY_COMPASS).isEmpty(), "Navigator drop discarded cleanly");

                // Respawn and claim to confirm vanishing sword and navigator were NOT stored inside the grave.
                ServerPlayer fresh = s.respawn(owner, deathPos);
                fresh.getInventory().clearContent();
                c.assertTrue(SoulGraves.claimNearest(fresh) == 1, "Reclaim grave #1 via /grave claim");
                c.assertTrue(s.countItem(fresh, Items.DIAMOND_PICKAXE) == 1, "Pickaxe restored");
                c.assertTrue(s.countItem(fresh, Items.EMERALD) == 12, "Emeralds restored");
                c.assertTrue(s.countItem(fresh, Items.IRON_CHESTPLATE) == 1, "Chestplate restored");
                c.assertTrue(s.countItem(fresh, Items.SHIELD) == 1, "Shield restored");
                c.assertTrue(s.countItem(fresh, Items.IRON_SWORD) == 0, "Vanishing-curse sword excluded from grave");
                c.assertTrue(s.countItem(fresh, Items.RECOVERY_COMPASS) == 0, "Navigator excluded from grave");

                boolean foundRenamed = false;
                for (int slot = 0; slot < 36; slot++) {
                    ItemStack st = fresh.getInventory().getItem(slot);
                    if (st.is(Items.DIAMOND_PICKAXE) && "GravePick".equals(st.getHoverName().getString())) {
                        foundRenamed = true;
                    }
                }
                c.assertTrue(foundRenamed, "Custom item name preserved through grave serialization");
                s.succeed();
            });
        }));
    }

    @GameTest(maxTicks = 400)
    public void reclaimByRightClickAndCommandWithOverflowAndReconnect(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> {
            ServerLevel level = c.getLevel();
            level.getGameRules().set(GameRules.KEEP_INVENTORY, false, s.server);
            Joined owner = s.survival("sg_claim", 4);
            ServerPlayer p = owner.player;
            BlockPos deathPos = p.blockPosition().immutable();
            s.trackPos(deathPos);

            // Grave #1: reclaim via real UseBlockCallback right-click.
            p.getInventory().setItem(0, new ItemStack(Items.GOLD_INGOT, 17));
            p.getInventory().setItem(1, new ItemStack(Items.LAPIS_LAZULI, 9));
            s.lethalHit(p, true);
            SoulGraves.GraveMeta grave1 = SoulGraves.readGraves(p).getFirst();
            BlockPos marker1 = grave1.pos();
            s.trackPos(marker1);

            ServerPlayer after1 = s.respawn(owner, deathPos);
            after1.getInventory().clearContent();
            var hit = new BlockHitResult(Vec3.atCenterOf(marker1), Direction.UP, marker1, false);
            InteractionResult useRes = UseBlockCallback.EVENT.invoker().interact(after1, level, InteractionHand.MAIN_HAND, hit);
            c.assertTrue(useRes == InteractionResult.SUCCESS_SERVER, "Owner right-click claims grave");
            c.assertTrue(level.getBlockState(marker1).isAir(), "Marker removed with AIR after right-click claim");
            c.assertTrue(s.newDropsOf(Items.SOUL_LANTERN).isEmpty(), "No free Soul Lantern dropped on claim");
            c.assertTrue(!SoulGraves.isProtectedMarker(level, marker1), "Marker removed from active index");
            c.assertTrue(SoulGraves.readGraves(after1).isEmpty(), "Grave #1 removed from NBT");
            c.assertTrue(s.countItem(after1, Items.GOLD_INGOT) == 17, "All 17 gold ingots restored");
            c.assertTrue(s.countItem(after1, Items.LAPIS_LAZULI) == 9, "All 9 lapis restored");

            // Grave #2: simulate restart clear + real native reconnect, then reclaim with FULL inventory for overflow test.
            after1.getInventory().clearContent();
            after1.getInventory().setItem(0, new ItemStack(Items.AMETHYST_SHARD, 7));
            after1.getInventory().setItem(1, new ItemStack(Items.COPPER_INGOT, 11));
            s.lethalHit(after1, true);
            SoulGraves.GraveMeta grave2 = SoulGraves.readGraves(after1).getFirst();
            BlockPos marker2 = grave2.pos();
            s.trackPos(marker2);

            s.respawn(owner, deathPos);
            SoulGraves.clearInMemory();
            c.assertTrue(!SoulGraves.isProtectedMarker(level, marker2), "In-memory index cleared before reconnect");

            s.reconnect(owner, reconnected -> {
                ServerPlayer rp = reconnected.player;
                c.assertTrue(SoulGraves.isProtectedMarker(level, marker2), "JOIN rehydrates grave marker into active index");
                c.assertTrue(SoulGraves.readGraves(rp).size() == 1, "Grave #2 persisted across real reconnect");

                // Simulate explosion removing the marker block: /grave claim must still work.
                level.setBlock(marker2, Blocks.AIR.defaultBlockState(), QUIET);
                rp.connection.teleport(deathPos.getX() + 0.5, deathPos.getY(), deathPos.getZ() + 0.5, 0.0F, 0.0F);
                reconnected.drain();

                // Fill all 36 main slots: atomic claim refuses without mutating grave or dropping world entities.
                for (int slot = 0; slot < 36; slot++) {
                    rp.getInventory().setItem(slot, new ItemStack(Items.COBBLESTONE, 1));
                }
                s.clearNewDrops();
                s.runCommand(rp, "grave claim");
                c.assertTrue(SoulGraves.readGraves(rp).size() == 1, "Grave #2 preserved intact when all 36 main slots are full");
                c.assertTrue(s.newDrops().isEmpty(), "Zero world overflow drops spawned when inventory is full");

                // Free 1 slot: claims exactly 1 stack atomically and leaves the other safely in Grave #2.
                rp.getInventory().setItem(0, ItemStack.EMPTY);
                s.runCommand(rp, "grave claim");
                c.assertTrue(SoulGraves.readGraves(rp).size() == 1, "Grave #2 kept remaining stack after 1-slot partial claim");
                c.assertTrue(s.countItem(rp, Items.AMETHYST_SHARD) == 7, "First stack (7 amethyst shards) delivered to slot 0");
                c.assertTrue(s.countItem(rp, Items.COPPER_INGOT) == 0, "Second stack remains safely in Grave #2");
                c.assertTrue(s.newDrops().isEmpty(), "Zero world drops spawned on partial claim");

                // Free 1 more slot: completes claim atomically and clears Grave #2.
                rp.getInventory().setItem(1, ItemStack.EMPTY);
                s.runCommand(rp, "grave claim");
                c.assertTrue(SoulGraves.readGraves(rp).isEmpty(), "Grave #2 cleared once final stack reclaimed");
                c.assertTrue(s.countItem(rp, Items.AMETHYST_SHARD) == 7, "All 7 amethyst shards retained");
                c.assertTrue(s.countItem(rp, Items.COPPER_INGOT) == 11, "All 11 copper ingots delivered atomically");
                c.assertTrue(s.newDrops().isEmpty(), "Zero world overflow drops spawned across full claim");
                s.succeed();
            });
        }));
    }

    @GameTest(maxTicks = 400)
    public void breakProtectionOwnerNonOwnerAndOrdinaryLantern(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> {
            ServerLevel level = c.getLevel();
            level.getGameRules().set(GameRules.KEEP_INVENTORY, false, s.server);
            Joined owner = s.survival("sg_owner", 2);
            Joined other = s.survival("sg_other", 4);
            BlockPos deathPos = owner.player.blockPosition().immutable();
            s.trackPos(deathPos);

            owner.player.getInventory().setItem(0, new ItemStack(Items.DIAMOND, 3));
            s.lethalHit(owner.player, true);
            SoulGraves.GraveMeta grave = SoulGraves.readGraves(owner.player).getFirst();
            BlockPos markerPos = grave.pos();
            BlockState markerState = level.getBlockState(markerPos);
            s.trackPos(markerPos);

            ServerPlayer ownerAlive = s.respawn(owner, deathPos);

            // Non-owner break blocked and right-click blocked.
            boolean otherCanBreak = PlayerBlockBreakEvents.BEFORE.invoker()
                .beforeBlockBreak(level, other.player, markerPos, markerState, null);
            c.assertTrue(!otherCanBreak, "Non-owner cannot break protected Soul Grave marker");

            var hit = new BlockHitResult(Vec3.atCenterOf(markerPos), Direction.UP, markerPos, false);
            InteractionResult otherUse = UseBlockCallback.EVENT.invoker()
                .interact(other.player, level, InteractionHand.MAIN_HAND, hit);
            c.assertTrue(otherUse == InteractionResult.FAIL, "Non-owner cannot claim another player's Soul Grave");
            c.assertTrue(level.getBlockState(markerPos).is(Blocks.SOUL_LANTERN), "Grave marker remains intact");

            // Owner break also blocked (prevents farming free Soul Lanterns).
            boolean ownerCanBreak = PlayerBlockBreakEvents.BEFORE.invoker()
                .beforeBlockBreak(level, ownerAlive, markerPos, markerState, null);
            c.assertTrue(!ownerCanBreak, "Owner cannot break active Soul Grave marker");
            c.assertTrue(SoulGraves.readGraves(ownerAlive).size() == 1, "Grave remains intact after blocked breaks");

            // Ordinary player-placed Soul Lantern outside the active index remains breakable and passes UseBlock.
            BlockPos ordinaryPos = c.absolutePos(new BlockPos(8, 2, 2));
            s.saveAndSet(ordinaryPos.below(), Blocks.STONE.defaultBlockState());
            s.saveAndSet(ordinaryPos, SoulGraves.MARKER_STATE);
            boolean ordinaryCanBreak = PlayerBlockBreakEvents.BEFORE.invoker()
                .beforeBlockBreak(level, other.player, ordinaryPos, SoulGraves.MARKER_STATE, null);
            c.assertTrue(ordinaryCanBreak, "Ordinary Soul Lantern remains breakable");

            var ordinaryHit = new BlockHitResult(Vec3.atCenterOf(ordinaryPos), Direction.UP, ordinaryPos, false);
            InteractionResult ordinaryUse = UseBlockCallback.EVENT.invoker()
                .interact(other.player, level, InteractionHand.MAIN_HAND, ordinaryHit);
            c.assertTrue(ordinaryUse == InteractionResult.PASS, "Ordinary Soul Lantern passes right-click through");
            s.succeed();
        }));
    }

    @GameTest(maxTicks = 400)
    public void excludesHardcoreKeepInventoryAdventureAndWrongMode(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> {
            ServerLevel level = c.getLevel();
            Joined joined = s.survival("sg_excl", 6);
            ServerPlayer p = joined.player;
            BlockPos deathPos = p.blockPosition().immutable();

            // 1. KEEP_INVENTORY = true
            level.getGameRules().set(GameRules.KEEP_INVENTORY, true, s.server);
            p.getInventory().setItem(0, new ItemStack(Items.IRON_INGOT, 4));
            c.assertTrue(!SoulGraves.deathEligible(p, level), "KEEP_INVENTORY=true excludes grave capture");
            c.assertTrue(!SoulGraves.tryCaptureDeath(p, level.damageSources().genericKill()), "No grave captured when KEEP_INVENTORY=true");
            c.assertTrue(SoulGraves.readGraves(p).isEmpty(), "Zero graves created with KEEP_INVENTORY=true");
            c.assertTrue(s.countItem(p, Items.IRON_INGOT) == 4, "Inventory untouched when excluded");

            // 2. Hardcore mode excluded
            level.getGameRules().set(GameRules.KEEP_INVENTORY, false, s.server);
            GameModes.state(p).putString("active", GameModes.Mode.HARDCORE.name());
            c.assertTrue(!SoulGraves.deathEligible(p, level), "Hardcore mode excludes grave capture");
            c.assertTrue(!SoulGraves.tryCaptureDeath(p, level.damageSources().genericKill()), "No grave captured in Hardcore");
            GameModes.state(p).putString("active", GameModes.Mode.SURVIVAL.name());

            // 3. Adventure GameType excluded
            p.setGameMode(GameType.ADVENTURE);
            c.assertTrue(!SoulGraves.deathEligible(p, level), "Adventure game type excludes grave capture");
            c.assertTrue(!SoulGraves.claimEligible(p, level), "Adventure game type cannot claim graves");
            c.assertTrue(!SoulGraves.tryCaptureDeath(p, level.damageSources().genericKill()), "No grave captured in Adventure");

            // 4. Creative GameType excluded
            p.setGameMode(GameType.CREATIVE);
            c.assertTrue(!SoulGraves.deathEligible(p, level), "Creative game type excludes grave capture");
            c.assertTrue(!SoulGraves.claimEligible(p, level), "Creative game type cannot claim graves");

            // 5. Wrong mode (CREATIVE player state in SURVIVAL world) excluded
            p.setGameMode(GameType.SURVIVAL);
            GameModes.state(p).putString("active", GameModes.Mode.CREATIVE.name());
            c.assertTrue(!SoulGraves.deathEligible(p, level), "Mismatched mode excludes grave capture");
            c.assertTrue(!SoulGraves.claimEligible(p, level), "Mismatched mode excludes grave claim");
            GameModes.state(p).putString("active", GameModes.Mode.SURVIVAL.name());

            c.assertTrue(p.blockPosition().equals(deathPos) || p.isAlive(), "Player remained alive through eligibility checks");
            c.assertTrue(SoulGraves.readGraves(p).isEmpty(), "No graves created during any exclusion test");
            s.succeed();
        }));
    }

    @GameTest(maxTicks = 400)
    public void toggleOffMaxFiveGravesAndFutureFormatNbt(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> {
            ServerLevel level = c.getLevel();
            level.getGameRules().set(GameRules.KEEP_INVENTORY, false, s.server);
            Joined owner = s.survival("sg_limits", 2);
            ServerPlayer p = owner.player;
            BlockPos deathPos = p.blockPosition().immutable();
            s.trackPos(deathPos);

            // 1. Toggle OFF persists across reconnect and causes vanilla death drop.
            s.runCommand(p, "grave off");
            c.assertTrue(!SoulGraves.isEnabled(p), "/grave off disables Soul Graves");
            s.reconnect(owner, reconnected -> {
                ServerPlayer rp = reconnected.player;
                c.assertTrue(!SoulGraves.isEnabled(rp), "/grave off persists across reconnect");

                rp.getInventory().setItem(0, new ItemStack(Items.COAL, 6));
                s.clearNewDrops();
                s.lethalHit(rp, true);
                c.assertTrue(SoulGraves.readGraves(rp).isEmpty(), "No grave created when toggle is OFF");
                int droppedCoal = s.newDropsOf(Items.COAL).stream().mapToInt(e -> e.getItem().getCount()).sum();
                c.assertTrue(droppedCoal == 6, "Vanilla drops ran while Soul Graves toggle was OFF");

                ServerPlayer alive = s.respawn(reconnected, deathPos);
                s.clearNewDrops();
                s.runCommand(alive, "grave on");
                c.assertTrue(SoulGraves.isEnabled(alive), "/grave on re-enables Soul Graves");

                // 2. Oversized stack refuses grave capture without deleting items.
                alive.getInventory().clearContent();
                ItemStack oversized = new ItemStack(Items.ENDER_PEARL, 20); // maxStackSize = 16
                alive.getInventory().setItem(0, oversized);
                c.assertTrue(!SoulGraves.tryCaptureDeath(alive, level.damageSources().genericKill()),
                    "Oversized stack aborts grave capture");
                c.assertTrue(alive.getInventory().getItem(0).getCount() == 20, "Oversized stack untouched on refusal");
                c.assertTrue(SoulGraves.readGraves(alive).isEmpty(), "No grave created for oversized stack");
                alive.getInventory().clearContent();

                // 3. Fill up to MAX_GRAVES (5), then verify 6th death refuses grave and drops vanilla items.
                for (int i = 0; i < SoulGraves.MAX_GRAVES; i++) {
                    BlockPos spot = c.absolutePos(new BlockPos(2 + i, 2, 2));
                    s.saveAndSet(spot.below(), Blocks.STONE.defaultBlockState());
                    s.saveAndSet(spot, Blocks.AIR.defaultBlockState());
                    s.saveAndSet(spot.above(), Blocks.AIR.defaultBlockState());
                    alive.connection.teleport(spot.getX() + 0.5, spot.getY(), spot.getZ() + 0.5, 0.0F, 0.0F);
                    reconnected.drain();
                    alive.getInventory().clearContent();
                    alive.getInventory().setItem(0, new ItemStack(Items.REDSTONE, i + 1));
                    s.lethalHit(alive, true);
                    alive = s.respawn(reconnected, spot);
                }
                c.assertTrue(SoulGraves.readGraves(alive).size() == SoulGraves.MAX_GRAVES,
                    "All 5 active graves stored");

                s.clearNewDrops();
                alive.getInventory().clearContent();
                alive.getInventory().setItem(0, new ItemStack(Items.QUARTZ, 8));
                s.lethalHit(alive, true);
                c.assertTrue(SoulGraves.readGraves(alive).size() == SoulGraves.MAX_GRAVES,
                    "6th death does not exceed max 5 graves");
                int droppedQuartz = s.newDropsOf(Items.QUARTZ).stream().mapToInt(e -> e.getItem().getCount()).sum();
                c.assertTrue(droppedQuartz == 8, "6th death drops quartz normally instead of deleting items");

                // 4. Forward-compatible unknown format = 99 NBT compound preserved untouched.
                ServerPlayer futurePlayer = s.respawn(reconnected, deathPos);
                s.clearNewDrops();
                CompoundTag futureTag = new CompoundTag();
                futureTag.putInt(SoulGraves.FIELD_FORMAT, 99);
                futureTag.putString("future_note", "preserve-me");
                GameModes.state(futurePlayer).put(SoulGraves.STATE_KEY, futureTag.copy());

                c.assertTrue(!SoulGraves.writable(futurePlayer), "Future format=99 is not writable");
                c.assertTrue(SoulGraves.setEnabled(futurePlayer, false) == 0, "/grave off refuses future format");
                c.assertTrue(SoulGraves.setEnabled(futurePlayer, true) == 0, "/grave on refuses future format");
                futurePlayer.getInventory().clearContent();
                futurePlayer.getInventory().setItem(0, new ItemStack(Items.IRON_NUGGET, 3));
                c.assertTrue(!SoulGraves.tryCaptureDeath(futurePlayer, level.damageSources().genericKill()),
                    "Death capture refuses future format");

                CompoundTag after = GameModes.state(futurePlayer).getCompound(SoulGraves.STATE_KEY).orElseThrow();
                c.assertTrue(after.equals(futureTag), "Future format=99 compound preserved byte-for-byte");

                // 5. Removed/non-existent dimension entries in pending_markers are pruned without leaking slots.
                CompoundTag prunedState = new CompoundTag();
                prunedState.putInt(SoulGraves.FIELD_FORMAT, SoulGraves.FORMAT_VERSION);
                prunedState.putBoolean(SoulGraves.FIELD_ENABLED, true);
                prunedState.putInt(SoulGraves.FIELD_NEXT_ID, 2);
                net.minecraft.nbt.ListTag pendingList = new net.minecraft.nbt.ListTag();
                CompoundTag removedDimEntry = new CompoundTag();
                removedDimEntry.putString(SoulGraves.FIELD_DIMENSION, "convergence:removed_dim");
                removedDimEntry.putInt(SoulGraves.FIELD_X, 0);
                removedDimEntry.putInt(SoulGraves.FIELD_Y, 64);
                removedDimEntry.putInt(SoulGraves.FIELD_Z, 0);
                pendingList.add(removedDimEntry);
                prunedState.put(SoulGraves.FIELD_PENDING_MARKERS, pendingList);
                GameModes.state(futurePlayer).put(SoulGraves.STATE_KEY, prunedState);
                SoulGraves.cleanupPendingMarkers(futurePlayer);
                c.assertTrue(SoulGraves.readPendingMarkers(futurePlayer).isEmpty(),
                    "Removed-dimension pending marker entry pruned cleanly");
                s.succeed();
            });
        }));
    }
}
