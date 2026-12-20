package dev.convergence;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.monster.illager.AbstractIllager;
import net.minecraft.world.entity.monster.illager.Evoker;
import net.minecraft.world.entity.monster.illager.Pillager;
import net.minecraft.world.entity.monster.illager.Vindicator;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BannerBlockEntity;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.phys.AABB;

/** End-to-end GameTests for /illagerbase place, empty mode, loot, garrison, and safety refusals. */
public class DeepslateIllagerBaseGameTests {
    private static final int PLATFORM_OFFSET_Y = 20;

    private static final class Scenario extends NativeSessionFixture {
        private final Consumer<Scenario> body;
        private BlockPos stagedOrigin;

        Scenario(GameTestHelper c, Consumer<Scenario> body) {
            super(c);
            this.body = body;
        }

        @Override void start() {
            body.accept(this);
            succeed();
        }

        BlockPos stagePlayer(Joined joined, int xOffset) {
            ServerLevel level = c.getLevel();
            BlockPos base = c.absolutePos(new BlockPos(xOffset, 0, 26));
            int feetY = Math.max(level.getMinY() + 12, base.getY() + PLATFORM_OFFSET_Y);
            if (feetY + DeepslateIllagerBase.HEIGHT >= level.getMaxY()) {
                feetY = level.getMaxY() - DeepslateIllagerBase.HEIGHT - 4;
            }
            BlockPos feet = new BlockPos(base.getX(), feetY, base.getZ());
            int minChunkX = (feet.getX() - 16) >> 4;
            int maxChunkX = (feet.getX() + 16) >> 4;
            int minChunkZ = (feet.getZ() - 28) >> 4;
            int maxChunkZ = (feet.getZ() + 8) >> 4;
            for (int cx = minChunkX; cx <= maxChunkX; cx++) {
                for (int cz = minChunkZ; cz <= maxChunkZ; cz++) {
                    level.getChunk(cx, cz);
                }
            }
            level.setBlock(feet.below(), Blocks.STONE.defaultBlockState(), Block.UPDATE_CLIENTS);
            level.setBlock(feet, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
            level.setBlock(feet.above(), Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
            joined.player.setGameMode(GameType.SURVIVAL);
            GameModes.state(joined.player).putString("active", GameModes.Mode.SURVIVAL.name());
            joined.player.setYRot(180f);
            joined.player.connection.teleport(feet.getX() + 0.5, feet.getY(), feet.getZ() + 0.5, 180f, 0f);
            joined.drain();
            c.assertValueEqual(joined.player.getDirection(), Direction.NORTH, "Staged player faces north");

            BlockPos origin = DeepslateIllagerBase.placementOrigin(joined.player);
            stagedOrigin = origin;
            clearArea(level, origin);
            return origin;
        }

        private void clearArea(ServerLevel level, BlockPos origin) {
            if (origin == null) return;
            AABB box = footprintBox(origin);
            for (AbstractIllager mob : level.getEntitiesOfClass(AbstractIllager.class, box.inflate(4.0))) {
                mob.discard();
            }
            BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
            for (int dy = 0; dy < DeepslateIllagerBase.HEIGHT; dy++) {
                for (int dz = 0; dz < DeepslateIllagerBase.DEPTH; dz++) {
                    for (int dx = 0; dx < DeepslateIllagerBase.WIDTH; dx++) {
                        cursor.set(origin.getX() + dx, origin.getY() + dy, origin.getZ() + dz);
                        if (!level.getBlockState(cursor).isAir()) {
                            level.setBlock(cursor, Blocks.AIR.defaultBlockState(),
                                Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS);
                        }
                    }
                }
            }
        }

        @Override void cleanup() {
            clearArea(c.getLevel(), stagedOrigin);
        }
    }

    private static AABB footprintBox(BlockPos origin) {
        return new AABB(
            origin.getX(), origin.getY(), origin.getZ(),
            origin.getX() + DeepslateIllagerBase.WIDTH,
            origin.getY() + DeepslateIllagerBase.HEIGHT,
            origin.getZ() + DeepslateIllagerBase.DEPTH);
    }

    private static int runCommand(ServerPlayer player, String command) {
        try {
            return player.level().getServer().getCommands().getDispatcher()
                .execute(command, player.createCommandSourceStack());
        } catch (CommandSyntaxException rejected) {
            return 0;
        }
    }

    private void assertStructurePaletteAndLoot(GameTestHelper c, ServerLevel level, BlockPos origin) {
        Set<Block> found = new HashSet<>();
        int banners = 0;
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int dy = 0; dy < DeepslateIllagerBase.HEIGHT; dy++) {
            for (int dz = 0; dz < DeepslateIllagerBase.DEPTH; dz++) {
                for (int dx = 0; dx < DeepslateIllagerBase.WIDTH; dx++) {
                    cursor.set(origin.getX() + dx, origin.getY() + dy, origin.getZ() + dz);
                    found.add(level.getBlockState(cursor).getBlock());
                    if (level.getBlockEntity(cursor) instanceof BannerBlockEntity banner
                        && !banner.getPatterns().layers().isEmpty()) {
                        banners++;
                    }
                }
            }
        }
        List<Block> required = List.of(
            Blocks.POLISHED_DEEPSLATE,
            Blocks.DEEPSLATE_BRICKS,
            Blocks.CRACKED_DEEPSLATE_BRICKS,
            Blocks.COBBLED_DEEPSLATE,
            Blocks.CHISELED_DEEPSLATE,
            Blocks.DEEPSLATE_TILES,
            Blocks.DEEPSLATE_TILE_STAIRS,
            Blocks.DEEPSLATE_TILE_SLAB,
            Blocks.DEEPSLATE_BRICK_WALL,
            Blocks.DARK_OAK_PLANKS,
            Blocks.DARK_OAK_LOG,
            Blocks.DARK_OAK_SLAB,
            Blocks.DARK_OAK_FENCE,
            Blocks.DARK_OAK_DOOR,
            Blocks.IRON_BARS,
            Blocks.IRON_CHAIN,
            Blocks.SOUL_LANTERN,
            Blocks.LANTERN,
            Blocks.LADDER,
            Blocks.FLETCHING_TABLE,
            Blocks.SMITHING_TABLE,
            Blocks.GRINDSTONE,
            Blocks.CARTOGRAPHY_TABLE,
            Blocks.LECTERN,
            Blocks.BREWING_STAND,
            Blocks.CAULDRON);
        for (Block block : required) {
            c.assertTrue(found.contains(block), "Keep must include vanilla block " + block);
        }
        c.assertTrue(banners >= 8, "Keep must include at least 8 ominous banners, found " + banners);

        HolderLookup.RegistryLookup<Enchantment> enchants = level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);

        // 1. Armory Chest
        c.assertTrue(level.getBlockEntity(origin.offset(DeepslateIllagerBase.ARMORY_CHEST)) instanceof ChestBlockEntity,
            "Armory Chest block entity exists");
        ChestBlockEntity armory = (ChestBlockEntity) level.getBlockEntity(origin.offset(DeepslateIllagerBase.ARMORY_CHEST));
        ItemStack crossbow = armory.getItem(0);
        c.assertTrue(crossbow.is(Items.CROSSBOW) && crossbow.isEnchanted(), "Armory holds an enchanted crossbow");
        c.assertValueEqual(crossbow.getEnchantments().getLevel(enchants.getOrThrow(Enchantments.QUICK_CHARGE)), 2,
            "Crossbow has Quick Charge II");
        c.assertValueEqual(crossbow.getEnchantments().getLevel(enchants.getOrThrow(Enchantments.PIERCING)), 2,
            "Crossbow has Piercing II");
        c.assertValueEqual(armory.getItem(1).getItem(), Items.ARROW, "Armory holds arrows");
        c.assertValueEqual(armory.getItem(1).getCount(), 48, "Armory arrow stack count");
        assertContainsItem(c, armory, Items.IRON_HELMET, "Armory holds iron helmet");
        assertContainsItem(c, armory, Items.IRON_CHESTPLATE, "Armory holds iron chestplate");
        assertContainsItem(c, armory, Items.IRON_LEGGINGS, "Armory holds iron leggings");
        assertContainsItem(c, armory, Items.IRON_BOOTS, "Armory holds iron boots");
        assertContainsItem(c, armory, Items.IRON_SWORD, "Armory holds iron sword");
        assertContainsItem(c, armory, Items.IRON_AXE, "Armory holds iron axe");
        assertContainsItem(c, armory, Items.EMERALD, "Armory holds emeralds");

        // 2. Upper Commander's Vault Chest
        c.assertTrue(level.getBlockEntity(origin.offset(DeepslateIllagerBase.VAULT_CHEST)) instanceof ChestBlockEntity,
            "Commander's Vault block entity exists");
        ChestBlockEntity vault = (ChestBlockEntity) level.getBlockEntity(origin.offset(DeepslateIllagerBase.VAULT_CHEST));
        ItemStack sword = vault.getItem(0);
        c.assertTrue(sword.is(Items.DIAMOND_SWORD) && sword.isEnchanted(), "Vault holds enchanted diamond sword");
        c.assertValueEqual(sword.getEnchantments().getLevel(enchants.getOrThrow(Enchantments.SHARPNESS)), 3,
            "Diamond sword has Sharpness III");
        ItemStack chestplate = vault.getItem(1);
        c.assertTrue(chestplate.is(Items.DIAMOND_CHESTPLATE) && chestplate.isEnchanted(),
            "Vault holds enchanted diamond chestplate");
        ItemStack pickaxe = vault.getItem(2);
        c.assertTrue(pickaxe.is(Items.DIAMOND_PICKAXE) && pickaxe.isEnchanted(),
            "Vault holds enchanted diamond pickaxe");
        assertContainsItem(c, vault, Items.GOLDEN_APPLE, "Vault holds golden apples");
        assertContainsItem(c, vault, Items.EXPERIENCE_BOTTLE, "Vault holds XP bottles");
        assertContainsItem(c, vault, Items.EMERALD, "Vault holds emeralds");
        ItemStack book = vault.getItem(7);
        c.assertTrue(book.is(Items.ENCHANTED_BOOK), "Vault holds enchanted book");
        ItemEnchantments stored = book.getOrDefault(DataComponents.STORED_ENCHANTMENTS, ItemEnchantments.EMPTY);
        c.assertValueEqual(stored.getLevel(enchants.getOrThrow(Enchantments.MENDING)), 1,
            "Enchanted book grants Mending I");

        // 3. Sub-Cellar Barrel
        c.assertTrue(level.getBlockEntity(origin.offset(DeepslateIllagerBase.SUBCELLAR_BARREL)) instanceof BarrelBlockEntity,
            "Sub-Cellar Barrel block entity exists");
        BarrelBlockEntity barrel = (BarrelBlockEntity) level.getBlockEntity(origin.offset(DeepslateIllagerBase.SUBCELLAR_BARREL));
        assertContainsItem(c, barrel, Items.SOUL_SAND, "Barrel holds soul sand");
        assertContainsItem(c, barrel, Items.NETHER_WART, "Barrel holds nether wart");
        assertContainsItem(c, barrel, Items.BLAZE_POWDER, "Barrel holds blaze powder");
        assertContainsItem(c, barrel, Items.GLOWSTONE_DUST, "Barrel holds glowstone dust");
        assertContainsItem(c, barrel, Items.REDSTONE, "Barrel holds redstone");
        assertContainsItem(c, barrel, Items.GLASS_BOTTLE, "Barrel holds glass bottles");
        assertContainsItem(c, barrel, Items.AMETHYST_SHARD, "Barrel holds amethyst shards");
        assertContainsItem(c, barrel, Items.ECHO_SHARD, "Barrel holds echo shard");
    }

    private static void assertContainsItem(GameTestHelper c, net.minecraft.world.Container container, Item expected, String message) {
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            if (container.getItem(slot).is(expected)) {
                return;
            }
        }
        c.assertTrue(false, message);
    }

    @GameTest(maxTicks = 1200)
    public void nonOpCannotPlaceIllagerBase(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> {
            var player = s.join("illager-nonop", 2);
            BlockPos origin = s.stagePlayer(player, 2);
            ServerLevel level = c.getLevel();
            var dispatcher = level.getServer().getCommands().getDispatcher();
            var root = dispatcher.getRoot().getChild("illagerbase");
            c.assertTrue(root != null, "/illagerbase command is registered");
            c.assertFalse(root.canUse(player.player.createCommandSourceStack()),
                "Non-OP cannot see or use /illagerbase");
            c.assertValueEqual(runCommand(player.player, "illagerbase place"), 0,
                "Non-OP execution of /illagerbase place is denied");
            c.assertFalse(DeepslateIllagerBase.place(
                player.player.createCommandSourceStack().withPermission(PermissionSet.ALL_PERMISSIONS),
                player.player, origin, false),
                "Forged elevated source cannot bypass actual OP2 check");
            c.assertTrue(level.getBlockState(origin.offset(9, 0, 9)).isAir(),
                "Denied placement leaves blocks untouched");
            c.assertTrue(level.getEntitiesOfClass(AbstractIllager.class, footprintBox(origin).inflate(2.0)).isEmpty(),
                "Denied placement spawns zero Illagers");

            // OP2 with stripped source permission is also denied.
            OperatorGameTests.level(player.player, LevelBasedPermissionSet.GAMEMASTER);
            c.assertFalse(DeepslateIllagerBase.place(
                player.player.createCommandSourceStack().withPermission(PermissionSet.NO_PERMISSIONS),
                player.player, origin, false),
                "OP2 with downgraded command source is still denied");
        }));
    }

    @GameTest(maxTicks = 1200)
    public void op2PlacesFullKeepWithLootAndGarrison(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> {
            var op = s.join("illager-op2", 2);
            OperatorGameTests.level(op.player, LevelBasedPermissionSet.GAMEMASTER);
            BlockPos origin = s.stagePlayer(op, 2);
            ServerLevel level = c.getLevel();
            c.assertTrue(level.getDifficulty() != Difficulty.PEACEFUL,
                "GameTest overworld must not be Peaceful when verifying garrison");

            c.assertValueEqual(runCommand(op.player, "illagerbase place"), 1,
                "OP2 executes /illagerbase place successfully");
            assertStructurePaletteAndLoot(c, level, origin);

            List<AbstractIllager> illagers = level.getEntitiesOfClass(AbstractIllager.class, footprintBox(origin));
            long pillagers = illagers.stream().filter(e -> e instanceof Pillager && e.isAlive()).count();
            long vindicators = illagers.stream().filter(e -> e instanceof Vindicator && e.isAlive()).count();
            long evokers = illagers.stream().filter(e -> e instanceof Evoker && e.isAlive()).count();
            c.assertValueEqual(illagers.size(), DeepslateIllagerBase.EXPECTED_GARRISON,
                "Keep spawns exactly 5 garrison Illagers");
            c.assertValueEqual(pillagers, 2L, "Keep spawns 2 Pillagers on watchtowers");
            c.assertValueEqual(vindicators, 2L, "Keep spawns 2 Vindicators in courtyard");
            c.assertValueEqual(evokers, 1L, "Keep spawns 1 Evoker in upper keep");
            for (Entity mob : illagers) {
                AbstractIllager illager = (AbstractIllager) mob;
                c.assertTrue(illager.isPersistenceRequired(),
                    "Every garrison Illager must have persistence required: " + illager.getType());
            }
        }));
    }

    @GameTest(maxTicks = 1200)
    public void emptyModePlacesKeepAndLootWithoutIllagers(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> {
            var op = s.join("illager-empty", 2);
            OperatorGameTests.level(op.player, LevelBasedPermissionSet.GAMEMASTER);
            BlockPos origin = s.stagePlayer(op, 2);
            ServerLevel level = c.getLevel();

            c.assertValueEqual(runCommand(op.player, "illagerbase place empty"), 1,
                "OP2 executes /illagerbase place empty successfully");
            assertStructurePaletteAndLoot(c, level, origin);
            c.assertTrue(level.getEntitiesOfClass(AbstractIllager.class, footprintBox(origin)).isEmpty(),
                "Empty mode spawns zero Illagers");
        }));
    }

    @GameTest(maxTicks = 1200)
    public void refusesPlayerOverlapBedrockAndDisallowedModes(GameTestHelper c) {
        NativeSessionFixture.startSerialized(c, () -> new Scenario(c, s -> {
            var op = s.join("illager-safe", 2);
            var bystander = s.join("illager-guest", 6);
            OperatorGameTests.level(op.player, LevelBasedPermissionSet.GAMEMASTER);
            BlockPos origin = s.stagePlayer(op, 2);
            ServerLevel level = c.getLevel();

            // 1. Overlapping player inside footprint.
            BlockPos inside = origin.offset(9, 1, 9);
            bystander.player.connection.teleport(inside.getX() + 0.5, inside.getY(), inside.getZ() + 0.5, 0f, 0f);
            bystander.drain();
            c.assertValueEqual(runCommand(op.player, "illagerbase place"), 0,
                "Placement refuses when another player overlaps the footprint");
            c.assertTrue(level.getBlockState(origin.offset(9, 0, 9)).isAir(),
                "Player-overlap refusal leaves footprint unchanged");

            // Move bystander well outside footprint.
            BlockPos safeSpot = origin.offset(-8, 1, 24);
            bystander.player.connection.teleport(safeSpot.getX() + 0.5, safeSpot.getY(), safeSpot.getZ() + 0.5, 0f, 0f);
            bystander.drain();

            // 2. Bedrock inside footprint.
            BlockPos bedrockPos = origin.offset(5, 2, 5);
            level.setBlock(bedrockPos, Blocks.BEDROCK.defaultBlockState(), Block.UPDATE_CLIENTS);
            try {
                c.assertValueEqual(runCommand(op.player, "illagerbase place"), 0,
                    "Placement refuses when footprint contains Bedrock");
                c.assertTrue(level.getBlockState(bedrockPos).is(Blocks.BEDROCK),
                    "Refused placement preserves Bedrock");
                c.assertTrue(level.getBlockState(origin.offset(9, 0, 9)).isAir(),
                    "Bedrock refusal leaves footprint unchanged");
            } finally {
                level.setBlock(bedrockPos, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
            }

            // 3. Out-of-bounds Y ranges.
            c.assertFalse(DeepslateIllagerBase.place(
                op.player.createCommandSourceStack(), op.player,
                new BlockPos(origin.getX(), level.getMaxY() - 5, origin.getZ()), false),
                "Placement refuses when top exceeds max build height");
            c.assertFalse(DeepslateIllagerBase.place(
                op.player.createCommandSourceStack(), op.player,
                new BlockPos(origin.getX(), level.getMinY() - 1, origin.getZ()), false),
                "Placement refuses when bottom is below min build height");

            // 4. Disallowed modes: HUB, ADVENTURE, MINIGAMES, and GameType.ADVENTURE.
            try {
                for (GameModes.Mode disallowed : List.of(
                    GameModes.Mode.HUB, GameModes.Mode.ADVENTURE, GameModes.Mode.MINIGAMES)) {
                    GameModes.state(op.player).putString("active", disallowed.name());
                    c.assertValueEqual(runCommand(op.player, "illagerbase place"), 0,
                        "Placement refuses in mode " + disallowed);
                }
                GameModes.state(op.player).putString("active", GameModes.Mode.SURVIVAL.name());
                op.player.setGameMode(GameType.ADVENTURE);
                c.assertValueEqual(runCommand(op.player, "illagerbase place"), 0,
                    "Placement refuses in GameType.ADVENTURE");
            } finally {
                GameModes.state(op.player).putString("active", GameModes.Mode.SURVIVAL.name());
                op.player.setGameMode(GameType.SURVIVAL);
            }

            c.assertTrue(level.getBlockState(origin.offset(9, 0, 9)).isAir(),
                "All refusals leave footprint empty");
            c.assertTrue(level.getEntitiesOfClass(AbstractIllager.class, footprintBox(origin).inflate(2.0)).isEmpty(),
                "All refusals spawn zero Illagers");
        }));
    }
}
