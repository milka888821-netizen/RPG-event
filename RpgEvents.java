package com.example.rpgevents;

import com.mojang.brigadier.Command;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.SpawnReason;
import net.minecraft.entity.attribute.EntityAttributes;
import net.minecraft.entity.mob.MobEntity;
import net.minecraft.entity.passive.WanderingTraderEntity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.math.BlockPos;
import net.minecraft.village.TradeOffer;
import net.minecraft.village.TradeOfferList;
import net.minecraft.world.Difficulty;
import net.minecraft.world.Heightmap;
import net.minecraft.world.World;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.UUID;

public class RpgEvents implements ModInitializer {
    private static final int EVENT_INTERVAL = 20 * 60 * 20; // 20 минут
    private static final int RAID_TIME = 20 * 60 * 10;      // 10 минут

    private static final class Raid {
        UUID player;
        ServerWorld world;
        Set<UUID> mobs = new HashSet<>();
        int ticksLeft = RAID_TIME;
    }

    private static final class Meteor {
        ServerWorld world;
        BlockPos target;
        int ticksLeft = 100;
    }

    private final List<Raid> raids = new ArrayList<>();
    private final List<Meteor> meteors = new ArrayList<>();
    private int timer = EVENT_INTERVAL;

    @Override
    public void onInitialize() {
        ServerTickEvents.END_SERVER_TICK.register(this::tick);
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> onDeath(entity.getUuid()));
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            raids.clear();
            meteors.clear();
            timer = EVENT_INTERVAL;
        });

        CommandRegistrationCallback.EVENT.register((dispatcher, access, env) -> {
            var root = CommandManager.literal("rpgevent").requires(s -> s.hasPermissionLevel(2));
            for (String name : new String[]{"raid", "meteor", "trader"}) {
                root.then(CommandManager.literal(name).executes(ctx -> {
                    ServerPlayerEntity player = ctx.getSource().getPlayerOrThrow();
                    if (!start(name, player)) {
                        say(player, "Здесь событие не запустить: нужен Верхний мир и открытое небо.", Formatting.GRAY);
                        return 0;
                    }
                    return Command.SINGLE_SUCCESS;
                }));
            }
            dispatcher.register(root);
        });
    }

    private void tick(MinecraftServer server) {
        if (--timer <= 0) {
            timer = EVENT_INTERVAL;
            List<ServerPlayerEntity> players = new ArrayList<>(server.getPlayerManager().getPlayerList());
            players.removeIf(p -> p.isSpectator() || p.isCreative() || !canHost(p));
            if (!players.isEmpty()) {
                ServerWorld world = server.getOverworld();
                ServerPlayerEntity player = players.get(world.random.nextInt(players.size()));
                String[] names = {"raid", "meteor", "trader"};
                start(names[world.random.nextInt(names.length)], player);
            }
        }

        Iterator<Raid> raidIterator = raids.iterator();
        while (raidIterator.hasNext()) {
            Raid raid = raidIterator.next();
            if (--raid.ticksLeft > 0) continue;
            for (UUID id : raid.mobs) {
                Entity mob = raid.world.getEntity(id);
                if (mob != null) mob.discard();
            }
            ServerPlayerEntity player = server.getPlayerManager().getPlayer(raid.player);
            if (player != null) say(player, "Налётчики отступили. Награды нет.", Formatting.GRAY);
            raidIterator.remove();
        }

        Iterator<Meteor> meteorIterator = meteors.iterator();
        while (meteorIterator.hasNext()) {
            Meteor meteor = meteorIterator.next();
            if (--meteor.ticksLeft > 0) continue;
            impact(meteor);
            meteorIterator.remove();
        }
    }

    private static boolean canHost(ServerPlayerEntity player) {
        ServerWorld world = player.getServerWorld();
        return world.getRegistryKey() == World.OVERWORLD && world.isSkyVisible(player.getBlockPos());
    }

    private boolean start(String name, ServerPlayerEntity player) {
        if (!canHost(player)) return false;
        return switch (name) {
            case "raid" -> startRaid(player);
            case "meteor" -> startMeteor(player);
            default -> startTrader(player);
        };
    }

    /** Точка на поверхности на расстоянии min..max от игрока, только в загруженных чанках. */
    private static BlockPos surfaceNear(ServerPlayerEntity player, int min, int max) {
        ServerWorld world = player.getServerWorld();
        for (int i = 0; i < 20; i++) {
            double angle = world.random.nextDouble() * Math.PI * 2;
            int distance = world.random.nextBetween(min, max);
            BlockPos flat = player.getBlockPos().add(
                    (int) (Math.cos(angle) * distance), 0, (int) (Math.sin(angle) * distance));
            if (!world.isChunkLoaded(flat)) continue;
            BlockPos top = world.getTopPosition(Heightmap.Type.MOTION_BLOCKING_NO_LEAVES, flat);
            if (world.getFluidState(top.down()).isEmpty()) return top;
        }
        return null;
    }

    private static <T extends MobEntity> T spawn(EntityType<T> type, ServerWorld world, BlockPos pos) {
        T mob = type.create(world);
        if (mob == null) return null;
        mob.refreshPositionAndAngles(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5, 0, 0);
        mob.initialize(world, world.getLocalDifficulty(pos), SpawnReason.EVENT, null, null);
        return world.spawnEntity(mob) ? mob : null;
    }

    private boolean startRaid(ServerPlayerEntity player) {
        ServerWorld world = player.getServerWorld();
        if (world.getDifficulty() == Difficulty.PEACEFUL) return false;
        if (raids.stream().anyMatch(r -> r.player.equals(player.getUuid()))) return false;
        BlockPos center = surfaceNear(player, 16, 24);
        if (center == null) return false;

        Raid raid = new Raid();
        raid.player = player.getUuid();
        raid.world = world;

        MobEntity leader = spawn(EntityType.VINDICATOR, world, center);
        if (leader == null) return false;
        leader.setCustomName(Text.literal("Командир налётчиков").formatted(Formatting.RED));
        leader.getAttributeInstance(EntityAttributes.GENERIC_MAX_HEALTH).setBaseValue(60);
        leader.setHealth(60);
        prepare(leader, player, raid);

        for (int i = 0; i < 3; i++) {
            MobEntity soldier = spawn(EntityType.PILLAGER, world, center);
            if (soldier != null) prepare(soldier, player, raid);
        }
        raids.add(raid);
        say(player, "Налёт! Убейте командира и его отряд.", Formatting.RED);
        world.playSound(null, player.getBlockPos(), SoundEvents.ENTITY_EVOKER_PREPARE_ATTACK,
                SoundCategory.HOSTILE, 1.5f, 0.7f);
        return true;
    }

    private static void prepare(MobEntity mob, ServerPlayerEntity player, Raid raid) {
        mob.setPersistent();
        mob.setGlowing(true);
        mob.setTarget(player);
        raid.mobs.add(mob.getUuid());
    }

    private void onDeath(UUID id) {
        Iterator<Raid> iterator = raids.iterator();
        while (iterator.hasNext()) {
            Raid raid = iterator.next();
            if (!raid.mobs.remove(id) || !raid.mobs.isEmpty()) continue;
            ServerPlayerEntity player = raid.world.getServer().getPlayerManager().getPlayer(raid.player);
            if (player != null) {
                player.getInventory().offerOrDrop(new ItemStack(Items.EMERALD, 12));
                player.getInventory().offerOrDrop(new ItemStack(Items.DIAMOND, 2));
                player.getInventory().offerOrDrop(new ItemStack(Items.GOLDEN_APPLE, 1));
                player.addExperience(100);
                say(player, "Налёт отбит! Награда получена.", Formatting.GREEN);
            }
            iterator.remove();
        }
    }

    private boolean startMeteor(ServerPlayerEntity player) {
        BlockPos target = surfaceNear(player, 30, 60);
        if (target == null) return false;
        Meteor meteor = new Meteor();
        meteor.world = player.getServerWorld();
        meteor.target = target;
        meteors.add(meteor);
        say(player, "В небе вспышка... Метеорит упадёт около X " + target.getX()
                + ", Z " + target.getZ(), Formatting.GOLD);
        return true;
    }

    private void impact(Meteor meteor) {
        ServerWorld world = meteor.world;
        BlockPos target = meteor.target;
        if (!world.isChunkLoaded(target)) return;

        world.spawnParticles(ParticleTypes.EXPLOSION_EMITTER,
                target.getX(), target.getY() + 1, target.getZ(), 1, 0, 0, 0, 0);
        world.playSound(null, target, SoundEvents.ENTITY_GENERIC_EXPLODE, SoundCategory.BLOCKS, 4f, 0.6f);

        Block[] ores = {Blocks.IRON_ORE, Blocks.GOLD_ORE, Blocks.GOLD_ORE, Blocks.DIAMOND_ORE};
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                if (Math.abs(dx) + Math.abs(dz) > 3) continue;
                BlockPos ground = world.getTopPosition(
                        Heightmap.Type.MOTION_BLOCKING_NO_LEAVES, target.add(dx, 0, dz)).down();
                // Меняем только природную землю, чтобы не ломать постройки.
                BlockState state = world.getBlockState(ground);
                if (!state.isIn(BlockTags.DIRT) && !state.isIn(BlockTags.SAND)
                        && !state.isIn(BlockTags.BASE_STONE_OVERWORLD)) continue;
                boolean core = Math.abs(dx) <= 1 && Math.abs(dz) <= 1;
                Block block = core ? ores[world.random.nextInt(ores.length)] : Blocks.BLACKSTONE;
                world.setBlockState(ground, block.getDefaultState());
            }
        }
    }

    private boolean startTrader(ServerPlayerEntity player) {
        ServerWorld world = player.getServerWorld();
        BlockPos pos = surfaceNear(player, 4, 10);
        if (pos == null) return false;
        WanderingTraderEntity trader = spawn(EntityType.WANDERING_TRADER, world, pos);
        if (trader == null) return false;
        trader.setCustomName(Text.literal("Торговец диковинами").formatted(Formatting.AQUA));
        trader.setDespawnDelay(20 * 60 * 5);

        TradeOfferList offers = trader.getOffers();
        offers.clear();
        offers.add(offer(10, Items.GOLDEN_APPLE, 1, 3));
        offers.add(offer(16, Items.ENDER_PEARL, 4, 2));
        offers.add(offer(24, Items.DIAMOND, 3, 2));
        offers.add(offer(20, Items.NAME_TAG, 1, 2));
        offers.add(offer(48, Items.TOTEM_OF_UNDYING, 1, 1));

        say(player, "Неподалёку появился торговец диковинами. Он уйдёт через 5 минут.", Formatting.AQUA);
        return true;
    }

    private static TradeOffer offer(int price, Item item, int count, int uses) {
        return new TradeOffer(new ItemStack(Items.EMERALD, price), new ItemStack(item, count), uses, 1, 0f);
    }

    private static void say(ServerPlayerEntity player, String message, Formatting color) {
        player.sendMessage(Text.literal(message).formatted(color), false);
    }
}
