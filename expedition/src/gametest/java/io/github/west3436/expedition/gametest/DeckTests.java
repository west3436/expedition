package io.github.west3436.expedition.gametest;

import io.github.west3436.expedition.ExpeditionMod;
import io.github.west3436.expedition.api.space.Space;
import io.github.west3436.expedition.mover.MoveJob;
import io.github.west3436.expedition.mover.MoveRequest;
import io.github.west3436.expedition.mover.MoveResult;
import io.github.west3436.expedition.mover.MoveSettings;
import io.github.west3436.expedition.mover.QuietBlocks;
import io.github.west3436.expedition.mover.ShipMover;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestAssertException;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

/**
 * The people aboard a big ship keep their deck under them while it is moved over several ticks
 * (#128). The ship is 48 blocks square with four decks and a roof, so its lowest floor, 2,304
 * blocks, is more than the last tick of a move carries. Somebody is on every deck, and in every tick
 * of the move, not only after it, each must be exactly where they stood, at one end or the other,
 * on a block of their deck.
 */
@GameTestHolder(ExpeditionMod.MOD_ID)
@PrefixGameTestTemplate(false)
public final class DeckTests {
    /** One at a time: each ship is some 37,000 positions. */
    private static final String BATCH = "decks_";

    private static final int TIMEOUT = 20_000;

    private static final TicketType<ChunkPos> HELD =
            TicketType.create("expedition_gametest_decks", Comparator.comparingLong(ChunkPos::toLong), TIMEOUT);

    private static final int SIDE = 48;

    /** The decks are this far apart, so each has four blocks of room. */
    private static final int STOREY = 5;

    private static final int DECKS = 4;
    private static final int ROOF = STOREY * DECKS;

    /** The most positions the last tick of a move carries on the default budget. */
    private static final int LAST_SLICE = 1_638;

    private DeckTests() {}

    // ---- The tests ----------------------------------------------------------------------

    /** On the default budget, 100 blocks east within the Overworld. */
    @GameTest(template = "empty", batch = BATCH + "1", timeoutTicks = TIMEOUT)
    public static void everyone_on_a_big_ship_keeps_their_deck(GameTestHelper h) {
        ServerLevel overworld = h.getLevel();
        BlockPos a = area(0);
        carries(h, overworld, a, overworld, a.offset(100, 0, 0), MoveSettings.DEFAULT, 3, true);
    }

    /**
     * Into the Nether on a budget that makes each deck take several ticks, so everyone arrives on a
     * deck that isn't whole yet. One of them walks across it all the while.
     * Above the Nether's roof, so that no lava flows into the box.
     */
    @GameTest(template = "empty", batch = BATCH + "2", timeoutTicks = TIMEOUT)
    public static void a_deck_that_takes_several_ticks_holds_its_people(GameTestHelper h) {
        BlockPos a = area(1);
        ServerLevel nether = level(h, Level.NETHER);
        MoveSettings slow = MoveSettings.DEFAULT.withBudget(2_000, ShipMover.SERVER_NANOS_PER_TICK);
        carries(h, h.getLevel(), a, nether, new BlockPos(a.getX(), 160, a.getZ()), slow, 30, true);
    }

    /**
     * Into Space, slowly enough that the people of the upper decks are there for longer than the two
     * seconds between ZAS³'s checks before the cabin's air follows: nobody is hurt by the vacuum.
     */
    @GameTest(template = "empty", batch = BATCH + "3", timeoutTicks = TIMEOUT)
    public static void nobody_is_hurt_by_space_before_the_air_arrives(GameTestHelper h) {
        BlockPos a = area(2);
        ServerLevel space = level(h, Space.DIMENSION);
        MoveSettings slow = MoveSettings.DEFAULT.withBudget(1_000, ShipMover.SERVER_NANOS_PER_TICK);
        // Nobody falls in Space, where there is no gravity, so the walker has nothing to show there.
        carries(h, h.getLevel(), a, space, new BlockPos(a.getX(), 100, a.getZ()), slow, 60, false);
    }

    // ---- The move -----------------------------------------------------------------------

    /** Somebody aboard: where they stood, relative to the ship, and what they must still be. */
    private static final class Rider {
        final String name;
        final UUID id;
        Vec3 stood;
        /** The highest block beneath them, relative to the ship. */
        BlockPos floor;

        float health;
        int arrivedAt = -1;

        Rider(String name, Entity entity) {
            this.name = name;
            this.id = entity.getUUID();
        }
    }

    private static final class Run {
        final List<Rider> riders = new ArrayList<>();
        final List<TestPassenger> players = new ArrayList<>();
        UUID walker;
        double walkerY;
        UUID frame;
        MoveJob job;
        int ticks;
        /** What went wrong first during the move. A wait would only go on waiting if it were thrown there. */
        GameTestAssertException problem;
    }

    private static void carries(
            GameTestHelper h,
            ServerLevel from,
            BlockPos a,
            ServerLevel to,
            BlockPos b,
            MoveSettings settings,
            int atLeast,
            boolean walking) {
        Run run = new Run();
        if (to != from) {
            force(to, box(b), true);
        }
        h.startSequence()
                .thenWaitUntil(() -> {
                    hold(h, from, box(a));
                    hold(h, to, box(b));
                })
                .thenExecute(() -> {
                    wipe(to, box(b));
                    build(from, a);
                    board(from, a, run, walking);
                })
                .thenIdle(20) // the boat and the item settle
                .thenExecute(() -> {
                    for (Rider r : run.riders) {
                        Entity e = from.getEntity(r.id);
                        h.assertTrue(e != null, r.name + " isn't aboard");
                        r.stood = e.position().subtract(Vec3.atLowerCornerOf(a));
                        BlockPos under = BlockPos.containing(e.position().subtract(0, 1.0E-3, 0));
                        while (from.getBlockState(under).isAir()) {
                            under = under.below();
                        }
                        r.floor = under.subtract(a);
                        r.health = e instanceof LivingEntity l ? l.getHealth() : 0;
                    }
                    h.assertTrue(SIDE * SIDE > LAST_SLICE, "the lowest floor fits in a move's last tick");
                    run.job = ShipMover.start(new MoveRequest(from, box(a), to, b), settings);
                    h.assertFalse(run.job.isDone(), "the move took one tick, or was refused");
                })
                .thenWaitUntil(() -> {
                    run.ticks++;
                    try {
                        for (Rider r : run.riders) {
                            stands(r, run, from, a, to, b);
                        }
                        if (run.walker != null) {
                            walks(run, from, a, to, b);
                        }
                    } catch (GameTestAssertException e) {
                        run.problem = run.problem == null ? e : run.problem;
                    }
                    h.assertTrue(run.job.isDone(), "the move is still going");
                })
                .thenExecute(() -> {
                    if (run.problem != null) {
                        throw run.problem;
                    }
                    MoveResult result = run.job.result().join();
                    h.assertTrue(result.moved(), "the move was refused: " + result.refusal());
                    h.assertTrue(result.ticks() >= atLeast, "the move took only " + result.ticks() + " ticks");
                    h.assertTrue(result.entitiesLeft() == 0, "the move carried " + result);
                    Set<Integer> arrivals = new HashSet<>();
                    for (Rider r : run.riders) {
                        h.assertTrue(r.arrivedAt >= 0, r.name + " didn't arrive");
                        arrivals.add(r.arrivedAt);
                    }
                    h.assertTrue(arrivals.size() > 1, "everyone arrived in one tick, not deck by deck");
                    // Each player is sent to their place once, and nowhere else.
                    for (TestPassenger p : run.players) {
                        Vec3 at = p.player().position();
                        List<Vec3> sent = p.sentTo();
                        h.assertTrue(
                                sent.size() == 1 && sent.get(0).distanceTo(at) < 1.0E-6,
                                "a player at " + at + " was sent to " + sent);
                    }
                    Entity frame = to.getEntity(run.frame);
                    h.assertTrue(
                            frame instanceof ItemFrame f
                                    && f.survives()
                                    && f.getItem().is(Items.DIAMOND),
                            "the item frame under a deck is " + frame);
                })
                // Long enough to fall, for ZAS³'s next checks, and for a frame's.
                .thenExecuteFor(110, () -> {
                    if (run.problem != null) {
                        throw run.problem; // a failed step doesn't stop the next, whose message would replace it
                    }
                    for (Rider r : run.riders) {
                        stands(r, run, from, a, to, b);
                    }
                    h.assertTrue(to.getEntity(run.frame) instanceof ItemFrame, "the item frame fell after arriving");
                })
                .thenExecute(() -> {
                    run.players.forEach(TestPassenger::leave);
                    wipe(from, box(a));
                    wipe(to, box(b));
                    if (to != from) {
                        force(to, box(b), false);
                    }
                })
                .thenSucceed();
    }

    /** Somebody is where they stood at one end, not falling, unhurt, with their floor there too. */
    private static void stands(Rider r, Run run, ServerLevel from, BlockPos a, ServerLevel to, BlockPos b) {
        Entity e = to.getEntity(r.id);
        boolean arrived = e != null
                && (to != from
                        || e.position().distanceTo(Vec3.atLowerCornerOf(b).add(r.stood))
                                < e.position()
                                        .distanceTo(Vec3.atLowerCornerOf(a).add(r.stood)));
        ServerLevel level = arrived ? to : from;
        BlockPos corner = arrived ? b : a;
        if (!arrived) {
            e = from.getEntity(r.id);
        }
        String when = " in tick " + run.ticks + " of the move, with " + floorLeft(from, a) + " of " + SIDE * SIDE
                + " blocks of the lowest floor still at the source";
        if (e == null || !e.isAlive()) {
            throw new GameTestAssertException(r.name + " is gone, " + (e == null ? "" : "at " + e.position() + " ")
                    + "having arrived in tick " + r.arrivedAt + "," + when);
        }
        if (arrived && r.arrivedAt < 0) {
            r.arrivedAt = run.ticks;
        }
        Vec3 expected = Vec3.atLowerCornerOf(corner).add(r.stood);
        if (e.position().distanceTo(expected) > 1.0E-3) {
            throw new GameTestAssertException(r.name + " is at " + e.position() + ", not " + expected + when);
        }
        // Players don't fall on the server, so look at the floor itself too.
        BlockPos floor = corner.offset(r.floor);
        if (level.getBlockState(floor).isAir()) {
            throw new GameTestAssertException(r.name + " has no floor at " + floor.toShortString() + when);
        }
        if (e instanceof LivingEntity l && l.getHealth() < r.health) {
            throw new GameTestAssertException(r.name + " has " + l.getHealth() + " health, not " + r.health + when);
        }
    }

    /** Somebody pushed across their deck at a sprinting player's pace never leaves its height. */
    private static void walks(Run run, ServerLevel from, BlockPos a, ServerLevel to, BlockPos b) {
        Entity e = to.getEntity(run.walker);
        double base = b.getY();
        if (e == null || (to == from && e.getX() < b.getX())) {
            e = from.getEntity(run.walker);
            base = a.getY();
        }
        if (e == null) {
            throw new GameTestAssertException("the walker is gone in tick " + run.ticks);
        }
        if (Math.abs(e.getY() - base - run.walkerY) > 1.0E-3) {
            throw new GameTestAssertException("the walker is " + (e.getY() - base) + " up the ship, not " + run.walkerY
                    + ", in tick " + run.ticks + " of the move");
        }
        // Back and forth along z, the way a deck is carried.
        double way = (run.ticks / 60) % 2 == 0 ? 0.3 : -0.3;
        e.setDeltaMovement(0, e.getDeltaMovement().y, way);
    }

    private static int floorLeft(ServerLevel level, BlockPos corner) {
        int left = 0;
        for (int x = 0; x < SIDE; x++) {
            for (int z = 0; z < SIDE; z++) {
                if (!level.getBlockState(corner.offset(x, 0, z)).isAir()) {
                    left++;
                }
            }
        }
        return left;
    }

    // ---- The ship and the people ----------------------------------------------------------

    /** Floors and a roof of stone bricks, walls of white concrete, which no heat crosses. */
    private static void build(ServerLevel level, BlockPos corner) {
        wipe(level, box(corner));
        for (int y = 0; y <= ROOF; y++) {
            for (int x = 0; x < SIDE; x++) {
                for (int z = 0; z < SIDE; z++) {
                    boolean wall = x == 0 || z == 0 || x == SIDE - 1 || z == SIDE - 1;
                    if (wall || y % STOREY == 0) {
                        set(level, corner.offset(x, y, z), Blocks.WHITE_CONCRETE.defaultBlockState());
                    }
                }
            }
        }
    }

    private static void board(ServerLevel level, BlockPos corner, Run run, boolean walking) {
        for (int deck = 0; deck < DECKS; deck++) {
            int y = deck * STOREY;
            String on = " on deck " + deck;
            // One near each end of the deck, as it is carried, and one across four blocks.
            add(run, "the villager early" + on, still(level, EntityType.VILLAGER, corner, 24.5, y + 1, 3.5));
            add(run, "the villager late" + on, still(level, EntityType.VILLAGER, corner, 24.5, y + 1, 44.5));
            add(run, "the pig across four blocks" + on, still(level, EntityType.PIG, corner, 12, y + 1, 24));

            set(level, corner.offset(30, y + 1, 30), Blocks.STONE_SLAB.defaultBlockState());
            add(run, "the pig on a slab" + on, still(level, EntityType.PIG, corner, 30.5, y + 1.5, 30.5));
            set(level, corner.offset(33, y + 1, 30), Blocks.WHITE_CARPET.defaultBlockState());
            add(run, "the pig on a carpet" + on, still(level, EntityType.PIG, corner, 33.5, y + 1.0625, 30.5));
            set(level, corner.offset(36, y + 1, 30), Blocks.OAK_FENCE.defaultBlockState());
            add(run, "the pig on a fence" + on, still(level, EntityType.PIG, corner, 36.5, y + 2.5, 30.5));

            // In mid-air above the deck, and staying there.
            Mob hovering = still(level, EntityType.PIG, corner, 39.5, y + 2.5, 30.5);
            hovering.setNoGravity(true);
            add(run, "the pig hovering" + on, hovering);

            Entity boat = EntityType.BOAT.create(level);
            boat.moveTo(corner.getX() + 6.5, corner.getY() + y + 1, corner.getZ() + 36.5, 0, 0);
            level.addFreshEntity(boat);
            Mob rower = still(level, EntityType.PIG, corner, 6.5, y + 1, 36.5);
            rower.startRiding(boat, true);
            add(run, "the boat" + on, boat);
            add(run, "the pig in the boat" + on, rower);

            ItemEntity item = new ItemEntity(
                    level,
                    corner.getX() + 18.5,
                    corner.getY() + y + 1,
                    corner.getZ() + 40.5,
                    new ItemStack(Items.EMERALD),
                    0,
                    0,
                    0);
            item.setNeverPickUp();
            item.setUnlimitedLifetime();
            level.addFreshEntity(item);
            add(run, "the item" + on, item);
        }

        // A frame hung from the block somebody on the deck above stands on.
        ItemFrame frame = new ItemFrame(level, corner.offset(24, 2 * STOREY - 1, 44), Direction.DOWN);
        frame.setItem(new ItemStack(Items.DIAMOND), false);
        level.addFreshEntity(frame);
        run.frame = frame.getUUID();

        if (walking) {
            Mob walker = still(level, EntityType.PIG, corner, 42.5, STOREY + 1, 4.5);
            run.walker = walker.getUUID();
            run.walkerY = STOREY + 1;

            for (int deck : new int[] {0, 2}) {
                TestPassenger player =
                        TestPassenger.at(level, Vec3.atLowerCornerOf(corner).add(20.5, deck * STOREY + 1, 46.5));
                run.players.add(player);
                add(run, "the player on deck " + deck, player.player());
            }
        }
    }

    private static void add(Run run, String name, Entity entity) {
        run.riders.add(new Rider(name, entity));
    }

    /**
     * A mob that goes nowhere of itself but falls and drifts as any other: one without AI wouldn't
     * fall. Its speed is saved with it, so it stays still as the new entity a dimension change makes.
     */
    private static Mob still(
            ServerLevel level, EntityType<? extends Mob> type, BlockPos corner, double x, double y, double z) {
        Mob mob = type.create(level);
        mob.moveTo(corner.getX() + x, corner.getY() + y, corner.getZ() + z, 0, 0);
        mob.getAttribute(Attributes.MOVEMENT_SPEED).setBaseValue(0);
        mob.setPersistenceRequired();
        level.addFreshEntity(mob);
        return mob;
    }

    // ---- The areas ------------------------------------------------------------------------

    private static BlockPos area(int index) {
        return new BlockPos(-20_480 + 512 * index, 100, 40_960);
    }

    private static BoundingBox box(BlockPos corner) {
        return BoundingBox.fromCorners(corner, corner.offset(SIDE - 1, ROOF, SIDE - 1));
    }

    private static ServerLevel level(GameTestHelper h, ResourceKey<Level> dimension) {
        ServerLevel level = h.getLevel().getServer().getLevel(dimension);
        if (level == null) {
            throw new GameTestAssertException("no " + dimension.location());
        }
        return level;
    }

    private static List<ChunkPos> chunks(BoundingBox box) {
        List<ChunkPos> chunks = new ArrayList<>();
        for (int x = (box.minX() - 1) >> 4; x <= (box.maxX() + 1) >> 4; x++) {
            for (int z = (box.minZ() - 1) >> 4; z <= (box.maxZ() + 1) >> 4; z++) {
                chunks.add(new ChunkPos(x, z));
            }
        }
        return chunks;
    }

    /** Loads the chunks around a box with their entities ticking, and throws until those have loaded. */
    private static void hold(GameTestHelper h, ServerLevel level, BoundingBox box) {
        for (ChunkPos c : chunks(box)) {
            level.getChunkSource().addRegionTicket(HELD, c, 2, c);
            level.getChunk(c.x, c.z);
        }
        for (ChunkPos c : chunks(box)) {
            h.assertTrue(level.areEntitiesLoaded(c.toLong()), "entities aren't loaded yet in " + c);
        }
    }

    /** Keeps a level with no player ticking: region tickets don't count. */
    private static void force(ServerLevel level, BoundingBox box, boolean forced) {
        for (ChunkPos c : chunks(box)) {
            level.setChunkForced(c.x, c.z, forced);
        }
    }

    private static void set(ServerLevel level, BlockPos pos, BlockState state) {
        level.setBlock(pos, state, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
    }

    private static void wipe(ServerLevel level, BoundingBox box) {
        for (Entity e : level.getEntities((Entity) null, AABB.of(box).inflate(2), e -> !(e instanceof Player))) {
            e.discard();
        }
        for (BlockPos p :
                BlockPos.betweenClosed(box.minX(), box.minY(), box.minZ(), box.maxX(), box.maxY(), box.maxZ())) {
            LevelChunk chunk = level.getChunkAt(p);
            QuietBlocks.takeBlockEntity(level, chunk, p);
            QuietBlocks.set(level, chunk, p, Blocks.AIR.defaultBlockState());
        }
    }
}
