package io.github.west3436.expedition.gametest;

import com.mojang.authlib.GameProfile;
import io.github.west3436.expedition.ExpeditionMod;
import io.github.west3436.expedition.api.space.Space;
import io.github.west3436.expedition.flight.Flight;
import io.github.west3436.expedition.flight.FlightOrder;
import io.github.west3436.expedition.flight.FlightPlan;
import io.github.west3436.expedition.flight.FlightRefusal;
import io.github.west3436.expedition.flight.Flights;
import io.github.west3436.expedition.mover.MoveRefusal;
import io.github.west3436.expedition.mover.QuietBlocks;
import io.github.west3436.expedition.registry.ExpeditionBlocks;
import io.github.west3436.expedition.ship.ShipBox;
import io.github.west3436.expedition.ship.ShipComputers;
import io.github.west3436.expedition.ship.ShuttleComputerBlockEntity;
import io.github.west3436.zas.api.atmosphere.Atmospheres;
import io.github.west3436.zas.api.atmosphere.ZoneInfo;
import io.github.west3436.zas.api.gas.GasParcel;
import io.github.west3436.zas.api.mutation.GasMutations;
import io.github.west3436.zas.api.mutation.MutationOutcome;
import io.github.west3436.zas.api.mutation.MutationResult;
import io.github.west3436.zas.api.mutation.SourceId;
import io.github.west3436.zas.api.mutation.ZonePins;
import io.github.west3436.zas.api.relocation.Relocations;
import java.util.Comparator;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestAssertException;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.gametest.framework.GameTestServer;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DirectionalBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.common.util.FakePlayerFactory;
import net.neoforged.neoforge.event.server.ServerAboutToStartEvent;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

/**
 * Flights (#29), and the M4 gate: a ship with a sealed cabin, a Shuttle Computer, a gas thruster and
 * a tank takes off from the Overworld, crosses in transit, lands on the Moon, flies back and lands
 * in the Overworld, and its cabin holds the same air at the end as at the start.
 *
 * <p>The ship's cabin is a hollow cube of Ship Hull, 5 blocks a side, whose 27 cells of air no heat
 * crosses; the computer, the thruster and the tank stand on its roof, so the box is 5 × 6 × 5. The
 * tanks are {@link TestGasTanks}, which keep their gas by position, so a ship that has moved is
 * refuelled where it is before it flies on.
 *
 * <p>Trips are kept short: the GameTests' flight settings scale the thrust model's time by {@value
 * #TIME_SCALE} and warm up for a second, so the round trip takes a few hundred ticks.
 */
@GameTestHolder(ExpeditionMod.MOD_ID)
@PrefixGameTestTemplate(false)
public final class FlightTests {
    /** The gate's batch. */
    public static final String GATE = "m4_gate";

    private static final String BATCH = "flights";

    /** How much of the model's time the GameTests' trips take. */
    static final double TIME_SCALE = 0.002;

    /** As the other far tests: a far chunk's entities load in real time, which can be slow. */
    static final int TIMEOUT = 20_000;

    /** The tests of a cabin's pins on the ground, which wait out ZAS³'s minute once or twice. */
    private static final int PIN_TIMEOUT = 6_000;

    private static final TicketType<ChunkPos> HELD =
            TicketType.create("expedition_gametest_flight", Comparator.comparingLong(ChunkPos::toLong), TIMEOUT);

    private static final SourceId SOURCE = SourceId.of(ExpeditionMod.MOD_ID, "gametest/flight");
    private static final ResourceLocation CO2 = ResourceLocation.fromNamespaceAndPath("zas", "carbon_dioxide");
    private static final ResourceLocation H2 = ResourceLocation.fromNamespaceAndPath("zas", "hydrogen");
    private static final ResourceLocation O2 = ResourceLocation.fromNamespaceAndPath("zas", "oxygen");

    private static final ResourceLocation OVERWORLD = ResourceLocation.fromNamespaceAndPath("expedition", "overworld");
    private static final ResourceLocation MOON = ResourceLocation.fromNamespaceAndPath("expedition", "moon");
    private static final ResourceKey<Level> MOON_LEVEL = ResourceKey.create(
            net.minecraft.core.registries.Registries.DIMENSION,
            ResourceLocation.fromNamespaceAndPath("expedition", "moon"));

    /** The cabin's side, and its cells of air. */
    static final int SIDE = 5;

    private static final int CELLS = 27;

    private static final BlockPos COMPUTER = new BlockPos(2, SIDE, 2);
    private static final BlockPos THRUSTER = COMPUTER.south();
    static final BlockPos TANK = THRUSTER.east();

    private static final GameProfile PILOT =
            new GameProfile(UUID.fromString("6f1c3a52-31a0-4c5e-9d0e-31a7c1a1e290"), "expedition_flight_pilot");
    private static final GameProfile STRANGER =
            new GameProfile(UUID.fromString("6f1c3a52-31a0-4c5e-9d0e-31a7c1a1e291"), "expedition_flight_stranger");

    private FlightTests() {}

    /**
     * Sets the short trips and the second's warm-up, and turns flights to the Nether on, on the
     * GameTest server only: the dev client and server load this source set too, and there the world's
     * own settings apply.
     */
    @EventBusSubscriber(modid = ExpeditionMod.MOD_ID)
    public static final class ShortTrips {
        private ShortTrips() {}

        /**
         * Sets the settings.
         *
         * @param event the event
         */
        @SubscribeEvent
        public static void onServerAboutToStart(ServerAboutToStartEvent event) {
            if (event.getServer() instanceof GameTestServer) {
                shortTrips(true);
            }
        }
    }

    /** Sets the GameTests' short trips, with flights to the Nether on or off. */
    static void shortTrips(boolean nether) {
        Flights.setSettings(() -> new Flights.Settings(TIME_SCALE, 4, 20, nether));
    }

    /** The GameTest server runs trips at the short time scale and warm-up these tests are timed for. */
    @GameTest(template = "empty", batch = BATCH)
    public static void the_gametest_server_runs_short_trips(GameTestHelper h) {
        Flights.Settings settings = Flights.settings();
        if (settings.tripTimeMultiplier() != TIME_SCALE || settings.warmUpTicks() != 20) {
            h.fail("trips run at " + settings + ", not the tests' time scale " + TIME_SCALE);
        }
        h.succeed();
    }

    // ---- The M4 gate --------------------------------------------------------------------

    /**
     * The M4 gate: the ship flies from the Overworld to the Moon, landing on a pad there, and back to
     * the Overworld's ground where it started. Its cabin arrives each time with the same cells, the
     * same moles of each gas and the same temperature, sealed.
     */
    @GameTest(template = "empty", batch = GATE, timeoutTicks = TIMEOUT)
    public static void a_ship_flies_to_the_moon_and_back_and_keeps_its_air(GameTestHelper h) {
        ServerLevel overworld = h.getLevel();
        ServerLevel moon = level(h, MOON_LEVEL);
        BlockPos a = area(0);
        // The Moon's pad, 13 blocks a side at y 120, above every hill; the ship's middle lands on 256, 256.
        BlockPos pad = new BlockPos(250, 120, 250);
        Run run = new Run();
        h.startSequence()
                .thenWaitUntil(() -> {
                    hold(h, overworld, box(a));
                    hold(h, moon, new BoundingBox(250, 0, 250, 262, 0, 262));
                })
                .thenExecute(() -> {
                    force(moon, new BoundingBox(250, 0, 250, 262, 0, 262), true);
                    for (BlockPos p : BlockPos.betweenClosed(pad, pad.offset(12, 0, 12))) {
                        moon.setBlock(p, Blocks.STONE.defaultBlockState(), Block.UPDATE_CLIENTS);
                    }
                    wipe(moon, new BoundingBox(250, 121, 250, 262, 130, 262));
                    build(overworld, a);
                    run.fill = seed(overworld, a);
                })
                .thenWaitUntil(() -> run.before = sealed(h, overworld, a, run))
                .thenExecute(() -> {
                    ShuttleComputerBlockEntity computer = computer(h, overworld, a);
                    FlightPlan plan = Flights.plan(overworld, computer, FlightOrder.land(MOON, 256, 256));
                    h.assertTrue(plan.feasible(), "the flight to the Moon is refused: " + plan.refusal());
                    h.assertValueEqual(plan.origin(), new BlockPos(254, 121, 254), "where the ship lands on the Moon");
                    h.assertTrue(plan.legs().get().liftOff() >= 256, "no lift-off leg: " + plan.legs());
                    h.assertTrue(plan.legs().get().landing() >= 256, "no landing leg: " + plan.legs());
                    run.flight =
                            Flights.launch(overworld, computer, FlightOrder.land(MOON, 256, 256), pilot(overworld));
                    h.assertFalse(run.flight.result().isDone(), "the launch was refused: " + run.flight.result());
                    h.assertValueEqual(run.flight.state(), Flight.State.COUNTDOWN, "the flight's state");
                })
                .thenWaitUntil(() -> landed(h, run.flight))
                .thenWaitUntil(() -> settled(h, moon, run.flight))
                .thenExecute(() -> {
                    Flight.Result result = run.flight.result().join();
                    h.assertValueEqual(result.level(), Optional.of(MOON_LEVEL), "where the ship arrived");
                    BlockPos b = result.origin().orElseThrow();
                    assertShip(h, moon, b);
                    h.assertTrue(overworld.getBlockState(a).isAir(), "the ship is still in the Overworld");
                    sameAir(h, run.before, zone(h, moon, b), "on the Moon");
                    run.moonCorner = b;
                    // The test tank keeps its gas by position: refuel the moved tank for the way back.
                    TestGasTanks.clear(a.offset(TANK));
                    TestGasTanks.fill(b.offset(TANK), Map.of(H2, 100.0, O2, 60.0));
                    ShuttleComputerBlockEntity computer = computer(h, moon, b);
                    int x = a.getX() + SIDE / 2;
                    int z = a.getZ() + SIDE / 2;
                    run.flight = Flights.launch(moon, computer, FlightOrder.land(OVERWORLD, x, z), pilot(overworld));
                    h.assertFalse(run.flight.result().isDone(), "the launch home was refused: " + run.flight.result());
                })
                .thenWaitUntil(() -> landed(h, run.flight))
                .thenWaitUntil(() -> settled(h, overworld, run.flight))
                .thenExecute(() -> {
                    Flight.Result result = run.flight.result().join();
                    h.assertValueEqual(result.level(), Optional.of(Level.OVERWORLD), "where the ship arrived home");
                    BlockPos c = result.origin().orElseThrow();
                    h.assertTrue(
                            c.getX() == a.getX() && c.getZ() == a.getZ(),
                            "the ship landed at " + c + ", not over " + a);
                    h.assertTrue(c.getY() < a.getY(), "the ship landed at " + c + ", not on the ground");
                    h.assertTrue(
                            overworld.getBlockState(c.below()).blocksMotion(), "the ship isn't on the ground at " + c);
                    assertShip(h, overworld, c);
                    h.assertTrue(moon.getBlockState(run.moonCorner).isAir(), "the ship is still on the Moon");
                    sameAir(h, run.before, zone(h, overworld, c), "home again");
                    TestGasTanks.clear(run.moonCorner.offset(TANK));
                    TestGasTanks.clear(c.offset(TANK));
                    wipe(overworld, box(c));
                    wipe(moon, new BoundingBox(250, 120, 250, 262, 130, 262));
                    force(moon, new BoundingBox(250, 0, 250, 262, 0, 262), false);
                })
                .thenSucceed();
    }

    /**
     * The 0.1.0 hand test's cabin: sealed, but holding only the Overworld's own air, so ZAS³ gives
     * it no zone (it dissolves a sealed room that matches the open air, CORE-052). It used to arrive
     * on the Moon as vacuum, and read "open air" at home again. Now the computer pins the cabin under
     * the ship's owner from when it has its box, and the flight pins it again as it leaves: it is a
     * zone of the open air's gas before the launch, arrives on the Moon as a zone of the air it left
     * with, and home again it stays a zone past the minute ZAS³ would otherwise dissolve it after.
     */
    @GameTest(template = "empty", batch = GATE, timeoutTicks = TIMEOUT)
    public static void a_cabin_of_plain_air_keeps_it_there_and_back(GameTestHelper h) {
        ServerLevel overworld = h.getLevel();
        ServerLevel moon = level(h, MOON_LEVEL);
        BlockPos a = area(5);
        // A pad of its own, away from the gate test's.
        BlockPos pad = new BlockPos(350, 120, 350);
        BoundingBox padColumns = new BoundingBox(350, 0, 350, 362, 0, 362);
        Run run = new Run();
        double[] outside = new double[1];
        h.startSequence()
                .thenWaitUntil(() -> {
                    hold(h, overworld, box(a));
                    hold(h, moon, padColumns);
                })
                .thenExecute(() -> {
                    force(moon, padColumns, true);
                    for (BlockPos p : BlockPos.betweenClosed(pad, pad.offset(12, 0, 12))) {
                        moon.setBlock(p, Blocks.STONE.defaultBlockState(), Block.UPDATE_CLIENTS);
                    }
                    wipe(moon, new BoundingBox(350, 121, 350, 362, 130, 362));
                    build(overworld, a);
                })
                // No gas is added: the cabin is a zone of the open air's gas, which the computer pins.
                .thenWaitUntil(() -> zone(h, overworld, a))
                .thenExecute(() -> {
                    outside[0] = openAir(overworld, a);
                    h.assertTrue(outside[0] > 90, "the Overworld's air is " + outside[0] + " kPa");
                    plainAir(h, zone(h, overworld, a), outside[0], "before the launch");
                    ShuttleComputerBlockEntity computer = computer(h, overworld, a);
                    run.flight =
                            Flights.launch(overworld, computer, FlightOrder.land(MOON, 356, 356), pilot(overworld));
                    h.assertFalse(run.flight.result().isDone(), "the launch was refused: " + run.flight.result());
                })
                .thenWaitUntil(() -> landed(h, run.flight))
                .thenWaitUntil(() -> settled(h, moon, run.flight))
                .thenExecute(() -> {
                    BlockPos b = run.flight.result().join().origin().orElseThrow();
                    plainAir(h, zone(h, moon, b), outside[0], "on the Moon");
                    run.moonCorner = b;
                    TestGasTanks.clear(a.offset(TANK));
                    TestGasTanks.fill(b.offset(TANK), Map.of(H2, 100.0, O2, 60.0));
                    int x = a.getX() + SIDE / 2;
                    int z = a.getZ() + SIDE / 2;
                    run.flight = Flights.launch(
                            moon, computer(h, moon, b), FlightOrder.land(OVERWORLD, x, z), pilot(overworld));
                    h.assertFalse(run.flight.result().isDone(), "the launch home was refused: " + run.flight.result());
                })
                .thenWaitUntil(() -> landed(h, run.flight))
                .thenWaitUntil(() -> settled(h, overworld, run.flight))
                .thenExecute(() -> plainAir(
                        h,
                        zone(h, overworld, run.flight.result().join().origin().orElseThrow()),
                        outside[0],
                        "home again"))
                // Longer than ZAS³'s minute: the ship's pin keeps the zone.
                .thenIdle(70 * 20)
                .thenExecute(() -> {
                    BlockPos c = run.flight.result().join().origin().orElseThrow();
                    plainAir(h, zone(h, overworld, c), outside[0], "a minute after landing home");
                    TestGasTanks.clear(run.moonCorner.offset(TANK));
                    TestGasTanks.clear(c.offset(TANK));
                    wipe(overworld, box(c));
                    wipe(moon, new BoundingBox(350, 120, 350, 362, 130, 362));
                    force(moon, padColumns, false);
                })
                .thenSucceed();
    }

    /** The cabin is its 27 cells, at the open air's pressure it left with. */
    private static void plainAir(GameTestHelper h, ZoneInfo zone, double outside, String where) {
        h.assertTrue(zone.cellCount() == CELLS, where + ": the cabin has " + zone.cellCount() + " cells");
        double p = zone.mixture().pressure();
        h.assertTrue(Math.abs(p - outside) < 1, where + ": the cabin is at " + p + " kPa, not " + outside);
    }

    // ---- The cabin's pins, on the ground ------------------------------------------------

    /**
     * The 0.1.0 hand test again, before any flight: a sealed cabin of plain air, on a ship whose
     * computer has its box, is a zone, and still one well past the minute after which ZAS³ dissolves
     * an unpinned room that matches the open air (CORE-052). The computer pins it.
     */
    @GameTest(template = "empty", batch = BATCH, timeoutTicks = PIN_TIMEOUT)
    public static void a_ships_sealed_cabin_of_plain_air_is_a_zone_without_flying(GameTestHelper h) {
        ServerLevel overworld = h.getLevel();
        BlockPos a = area(6);
        h.startSequence()
                .thenWaitUntil(() -> hold(h, overworld, box(a)))
                .thenExecute(() -> build(overworld, a))
                .thenIdle(70 * 20)
                .thenExecute(() -> {
                    plainAir(h, zone(h, overworld, a), openAir(overworld, a), "70 s after it was built");
                    wipe(overworld, box(a));
                })
                .thenSucceed();
    }

    /**
     * Changing the box takes the old box's pins off: with a box of the computer alone, the cabin
     * dissolves into the open air after ZAS³'s minute. Fitting the box to the ship pins it again, and
     * it stays a zone past that minute.
     */
    @GameTest(template = "empty", batch = BATCH, timeoutTicks = PIN_TIMEOUT)
    public static void a_new_box_drops_the_old_pins_and_fitting_the_ship_pins_the_cabin(GameTestHelper h) {
        ServerLevel overworld = h.getLevel();
        BlockPos a = area(7);
        h.startSequence()
                .thenWaitUntil(() -> hold(h, overworld, box(a)))
                .thenExecute(() -> build(overworld, a))
                .thenWaitUntil(() -> zone(h, overworld, a))
                .thenExecute(() -> ShipComputers.setBox(computer(h, overworld, a, false), ShipBox.CONSOLE))
                .thenIdle(60 * 20)
                .thenWaitUntil(() -> noZone(h, overworld, a, "with a box of the computer alone"))
                .thenExecute(() -> {
                    ShuttleComputerBlockEntity computer = computer(h, overworld, a, false);
                    h.assertTrue(
                            ShipComputers.fit(overworld, computer).isPresent(), "the box wasn't fitted to the ship");
                    computer(h, overworld, a);
                })
                .thenIdle(70 * 20)
                .thenExecute(() -> {
                    plainAir(h, zone(h, overworld, a), openAir(overworld, a), "70 s after the box was fitted");
                    wipe(overworld, box(a));
                })
                .thenSucceed();
    }

    /** Breaking the computer takes its pins off: the cabin goes back to the open air after ZAS³'s minute. */
    @GameTest(template = "empty", batch = BATCH, timeoutTicks = PIN_TIMEOUT)
    public static void breaking_the_computer_lets_the_cabin_go_back_to_the_open_air(GameTestHelper h) {
        ServerLevel overworld = h.getLevel();
        BlockPos a = area(8);
        h.startSequence()
                .thenWaitUntil(() -> hold(h, overworld, box(a)))
                .thenExecute(() -> build(overworld, a))
                .thenWaitUntil(() -> zone(h, overworld, a))
                .thenExecute(() -> {
                    overworld.destroyBlock(a.offset(COMPUTER), false);
                    h.assertTrue(overworld.getBlockState(a.offset(COMPUTER)).isAir(), "the computer is still there");
                })
                .thenIdle(60 * 20)
                .thenWaitUntil(() -> noZone(h, overworld, a, "with the computer broken"))
                .thenExecute(() -> wipe(overworld, box(a)))
                .thenSucceed();
    }

    /**
     * A cabin left open when the box is set has nothing to pin, but becomes a zone once it is sealed,
     * at the computer's next pin. Opened again and shut, it is still a zone of the open air's gas past
     * ZAS³'s minute: ZAS³ keeps a pinned zone through a breach.
     */
    @GameTest(template = "empty", batch = BATCH, timeoutTicks = PIN_TIMEOUT)
    public static void a_cabin_sealed_after_its_box_is_set_becomes_a_zone_and_stays_one(GameTestHelper h) {
        ServerLevel overworld = h.getLevel();
        BlockPos a = area(9);
        BlockPos hole = a.offset(0, SIDE / 2, SIDE / 2);
        BlockState hull = ExpeditionBlocks.SHIP_HULL.get().defaultBlockState();
        h.startSequence()
                .thenWaitUntil(() -> hold(h, overworld, box(a)))
                .thenExecute(() -> {
                    build(overworld, a);
                    overworld.setBlock(hole, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
                })
                .thenIdle(3 * ShuttleComputerBlockEntity.PIN_PERIOD * 20)
                .thenExecute(() -> noZone(h, overworld, a, "open"))
                .thenExecute(() -> overworld.setBlock(hole, hull, Block.UPDATE_ALL))
                .thenWaitUntil(() -> zone(h, overworld, a))
                .thenExecute(() -> overworld.setBlock(hole, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL))
                .thenIdle(5 * 20)
                .thenExecute(() -> h.assertTrue(
                        Atmospheres.zoneAt(overworld, Vec3.atCenterOf(middle(a)))
                                .isPresent(),
                        "the cabin isn't a zone while it is open"))
                .thenExecute(() -> overworld.setBlock(hole, hull, Block.UPDATE_ALL))
                .thenIdle(70 * 20)
                .thenExecute(() -> {
                    plainAir(h, zone(h, overworld, a), openAir(overworld, a), "70 s after it was shut again");
                    wipe(overworld, box(a));
                })
                .thenSucceed();
    }

    /** The open air's pressure, beside the ship. */
    private static double openAir(ServerLevel level, BlockPos corner) {
        return Atmospheres.at(level, corner.offset(-1, 1, -1)).pressure();
    }

    /** Throws unless the cabin is no zone: the open air's. */
    private static void noZone(GameTestHelper h, ServerLevel level, BlockPos corner, String when) {
        h.assertTrue(
                Atmospheres.zoneAt(level, Vec3.atCenterOf(middle(corner))).isEmpty(),
                when + ", the cabin is still a zone");
    }

    // ---- The rules ----------------------------------------------------------------------

    /**
     * Anyone may plot, but only the computer's owner or an operator may launch: a stranger is refused
     * as not_owner, and nothing counts down.
     */
    @GameTest(template = "empty", batch = BATCH, timeoutTicks = TIMEOUT)
    public static void only_the_owner_or_an_operator_may_launch(GameTestHelper h) {
        ServerLevel overworld = h.getLevel();
        BlockPos a = area(1);
        h.startSequence()
                .thenWaitUntil(() -> hold(h, overworld, box(a)))
                .thenExecute(() -> {
                    build(overworld, a);
                    ShuttleComputerBlockEntity computer = computer(h, overworld, a);
                    ServerPlayer stranger = FakePlayerFactory.get(overworld, STRANGER);
                    FlightOrder order = FlightOrder.orbit(OVERWORLD, a.getX(), a.getZ());
                    h.assertTrue(Flights.plan(overworld, computer, order).feasible(), "a stranger can't plot");
                    Flight flight = Flights.launch(overworld, computer, order, stranger);
                    h.assertTrue(
                            flight.result().isDone()
                                    && flight.result().join().refusal().equals(Optional.of(FlightRefusal.NOT_OWNER)),
                            "a stranger's launch gave " + flight.result());
                    h.assertFalse(
                            Flights.launching(overworld, computer.getBlockPos()), "a stranger's launch counts down");
                    h.assertTrue(Flights.mayLaunch(computer, pilot(overworld)), "the owner may not launch");
                    PlayerList players = overworld.getServer().getPlayerList();
                    players.op(STRANGER);
                    try {
                        h.assertTrue(Flights.mayLaunch(computer, stranger), "an operator may not launch");
                    } finally {
                        players.deop(STRANGER);
                    }
                    TestGasTanks.clear(a.offset(TANK));
                    wipe(overworld, box(a));
                })
                .thenSucceed();
    }

    /**
     * A landing over ground that varies by more than 4 blocks is refused as too_uneven, and one over
     * ground that varies by 4 is allowed.
     */
    @GameTest(template = "empty", batch = BATCH, timeoutTicks = TIMEOUT)
    public static void a_landing_on_uneven_ground_is_refused(GameTestHelper h) {
        ServerLevel overworld = h.getLevel();
        BlockPos a = area(2);
        int x = a.getX() + 64 + SIDE / 2;
        int z = a.getZ() + SIDE / 2;
        BoundingBox site = new BoundingBox(x - 2, overworld.getMinBuildHeight(), z - 2, x + 2, a.getY(), z + 2);
        h.startSequence()
                .thenWaitUntil(() -> {
                    hold(h, overworld, box(a));
                    hold(h, overworld, site);
                })
                .thenExecute(() -> {
                    build(overworld, a);
                    ShuttleComputerBlockEntity computer = computer(h, overworld, a);
                    FlightOrder order = FlightOrder.land(OVERWORLD, x, z);
                    int ground =
                            overworld.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.OCEAN_FLOOR, x, z)
                                    - 1;
                    BlockPos corner = new BlockPos(x - 2, ground + 1, z - 2);
                    for (int i = 0; i < 5; i++) {
                        overworld.setBlock(corner.above(i), Blocks.STONE.defaultBlockState(), Block.UPDATE_CLIENTS);
                    }
                    FlightPlan rough = Flights.plan(overworld, computer, order);
                    h.assertValueEqual(rough.refusal(), Optional.of(FlightRefusal.TOO_UNEVEN), "a 5-block pillar");
                    overworld.setBlock(corner.above(4), Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
                    FlightPlan fine = Flights.plan(overworld, computer, order);
                    h.assertTrue(fine.feasible(), "a 4-block pillar is refused: " + fine.refusal());
                    h.assertValueEqual(fine.origin().getY(), ground + 5, "the ship rests on the highest ground");
                    for (int i = 0; i < 4; i++) {
                        overworld.setBlock(corner.above(i), Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
                    }
                    TestGasTanks.clear(a.offset(TANK));
                    wipe(overworld, box(a));
                })
                .thenSucceed();
    }

    /**
     * A ship whose box reaches past the top or the bottom of the world is refused, plotted or
     * launched, before any countdown (#127): the mover throws for such a box, which stopped the server
     * at lift-off. With the box back inside, the same ship may fly.
     */
    @GameTest(template = "empty", batch = BATCH, timeoutTicks = TIMEOUT)
    public static void a_box_past_the_build_height_is_refused(GameTestHelper h) {
        ServerLevel overworld = h.getLevel();
        BlockPos top = area(0).north(1_024).atY(overworld.getMaxBuildHeight() - 20);
        BlockPos bottom = area(1).north(1_024).atY(overworld.getMinBuildHeight() + 14);
        h.startSequence()
                .thenWaitUntil(() -> {
                    hold(h, overworld, box(top));
                    hold(h, overworld, box(bottom));
                })
                .thenExecute(() -> {
                    for (BlockPos a : new BlockPos[] {top, bottom}) {
                        boolean up = a == top;
                        String which = "a box past the " + (up ? "top" : "bottom");
                        build(overworld, a);
                        ShuttleComputerBlockEntity computer = computer(h, overworld, a);
                        ShipBox fits = computer.box();
                        FlightOrder order = FlightOrder.orbit(OVERWORLD, a.getX(), a.getZ());
                        ShipComputers.setBox(
                                computer,
                                new ShipBox(
                                        fits.front(),
                                        fits.back(),
                                        fits.left(),
                                        fits.right(),
                                        fits.up() + (up ? 20 : 0),
                                        fits.down() + (up ? 0 : 20)));
                        h.assertValueEqual(
                                Flights.plan(overworld, computer, order).refusal(),
                                Optional.of(MoveRefusal.OUTSIDE_BUILD_HEIGHT),
                                "the plan of " + which);
                        Flight flight = Flights.launch(overworld, computer, order, pilot(overworld));
                        h.assertTrue(flight.result().isDone(), "the launch of " + which + " is counting down");
                        h.assertValueEqual(
                                flight.result().join().refusal(),
                                Optional.of(MoveRefusal.OUTSIDE_BUILD_HEIGHT),
                                "the launch of " + which);
                        ShipComputers.setBox(computer, fits);
                        FlightPlan plan = Flights.plan(overworld, computer, order);
                        h.assertTrue(plan.feasible(), "the ship's own box is refused: " + plan.refusal());
                        TestGasTanks.clear(a.offset(TANK));
                        wipe(overworld, box(a));
                    }
                })
                .thenSucceed();
    }

    /**
     * The landing site is reserved at departure: another ship can't plan to land there. When the
     * trip ends with the site blocked, the ship arrives in orbit above it instead, in Space, and the
     * flight says why.
     */
    @GameTest(template = "empty", batch = BATCH, timeoutTicks = TIMEOUT)
    public static void a_blocked_landing_site_sends_the_ship_into_orbit(GameTestHelper h) {
        ServerLevel overworld = h.getLevel();
        ServerLevel space = level(h, Space.DIMENSION);
        BlockPos a = area(3);
        BlockPos other = area(4);
        int x = a.getX() + 64 + SIDE / 2;
        int z = a.getZ() + SIDE / 2;
        BoundingBox site = new BoundingBox(x - 2, overworld.getMinBuildHeight(), z - 2, x + 2, a.getY(), z + 2);
        Run run = new Run();
        h.startSequence()
                .thenWaitUntil(() -> {
                    hold(h, overworld, box(a));
                    hold(h, overworld, box(other));
                    hold(h, overworld, site);
                })
                .thenExecute(() -> {
                    build(overworld, a);
                    build(overworld, other);
                    run.flight = Flights.launch(
                            overworld, computer(h, overworld, a), FlightOrder.land(OVERWORLD, x, z), pilot(overworld));
                    h.assertFalse(run.flight.result().isDone(), "the launch was refused: " + run.flight.result());
                })
                .thenWaitUntil(() -> h.assertTrue(
                        run.flight.state() == Flight.State.IN_TRANSIT, "the flight is " + run.flight.state()))
                .thenExecute(() -> {
                    FlightPlan second =
                            Flights.plan(overworld, computer(h, overworld, other), FlightOrder.land(OVERWORLD, x, z));
                    h.assertValueEqual(second.refusal(), Optional.of(FlightRefusal.RESERVED), "a second ship's plan");
                    BlockPos in = run.flight.plan().origin().offset(2, 1, 2);
                    overworld.setBlock(in, Blocks.STONE.defaultBlockState(), Block.UPDATE_CLIENTS);
                    run.stone = in;
                })
                .thenWaitUntil(() -> landed(h, run.flight))
                .thenExecute(() -> {
                    Flight.Result result = run.flight.result().join();
                    h.assertValueEqual(result.level(), Optional.of(Space.DIMENSION), "where the ship arrived");
                    h.assertValueEqual(result.landingRefusal(), Optional.of(MoveRefusal.BLOCKED), "why it didn't land");
                    BlockPos b = result.origin().orElseThrow();
                    h.assertValueEqual(b.getY(), Flights.ORBIT_Y, "the orbit's height");
                    assertShip(h, space, b);
                    overworld.setBlock(run.stone, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
                    TestGasTanks.clear(a.offset(TANK));
                    TestGasTanks.clear(other.offset(TANK));
                    wipe(space, box(b));
                    wipe(overworld, box(other));
                })
                .thenSucceed();
    }

    // ---- The ship -----------------------------------------------------------------------

    private static final class Run {
        CompletableFuture<MutationResult> fill;
        ZoneInfo before;
        Flight flight;
        BlockPos moonCorner;
        BlockPos stone;
    }

    /** A test's area: chunk-aligned, inside the Overworld's square and far from the other tests'. */
    static BlockPos area(int index) {
        return new BlockPos(-3_584 + 1_024 * index, 100, 3_584);
    }

    /** The ship's box, with its cabin's lowest corner at {@code corner}. */
    static BoundingBox box(BlockPos corner) {
        // Up to the top of the computer, a 2 x 2 console on the roof.
        return BoundingBox.fromCorners(corner, corner.offset(SIDE - 1, SIDE + 1, SIDE - 1));
    }

    /** The pilot, who owns every computer the tests build. */
    private static ServerPlayer pilot(ServerLevel level) {
        return FakePlayerFactory.get(level, PILOT);
    }

    /**
     * Builds the ship: the cabin of Ship Hull, and on its roof the computer facing north, the thruster
     * south of it with its nozzle pointing south, and the tank east of the thruster, full.
     */
    static void build(ServerLevel level, BlockPos corner) {
        wipe(level, box(corner));
        BlockState hull = ExpeditionBlocks.SHIP_HULL.get().defaultBlockState();
        for (int x = 0; x < SIDE; x++) {
            for (int y = 0; y < SIDE; y++) {
                for (int z = 0; z < SIDE; z++) {
                    boolean wall = x == 0 || y == 0 || z == 0 || x == SIDE - 1 || y == SIDE - 1 || z == SIDE - 1;
                    if (wall) {
                        level.setBlock(corner.offset(x, y, z), hull, Block.UPDATE_CLIENTS);
                    }
                }
            }
        }
        TestComputers.place(level, corner.offset(COMPUTER), Direction.NORTH);
        level.setBlock(
                corner.offset(THRUSTER),
                ExpeditionBlocks.GAS_THRUSTER
                        .get()
                        .defaultBlockState()
                        .setValue(DirectionalBlock.FACING, Direction.SOUTH),
                Block.UPDATE_ALL);
        level.setBlock(corner.offset(TANK), TestGasTanks.TANK.defaultBlockState(), Block.UPDATE_ALL);
        TestGasTanks.fill(corner.offset(TANK), Map.of(H2, 100.0, O2, 60.0));
        if (level.getBlockEntity(corner.offset(COMPUTER)) instanceof ShuttleComputerBlockEntity computer) {
            computer.setOwner(PILOT.getId(), PILOT.getName());
            ShipComputers.setBox(computer, ShipBox.fromWorld(box(corner), computer.getBlockPos(), computer.facing()));
        }
    }

    static ShuttleComputerBlockEntity computer(GameTestHelper h, ServerLevel level, BlockPos corner) {
        return computer(h, level, corner, true);
    }

    /** The ship's computer, and unless {@code boxed} is false, with the box of the whole ship. */
    private static ShuttleComputerBlockEntity computer(
            GameTestHelper h, ServerLevel level, BlockPos corner, boolean boxed) {
        if (level.getBlockEntity(corner.offset(COMPUTER)) instanceof ShuttleComputerBlockEntity computer) {
            if (boxed) {
                h.assertValueEqual(computer.worldBox(), box(corner), "the computer's box");
            }
            return computer;
        }
        throw new GameTestAssertException("no computer at " + corner.offset(COMPUTER) + " in " + level.dimension());
    }

    /** The ship is at {@code corner}: its hull, computer, thruster and tank. */
    static void assertShip(GameTestHelper h, ServerLevel level, BlockPos corner) {
        h.assertTrue(
                level.getBlockState(corner).is(ExpeditionBlocks.SHIP_HULL.get()),
                "no hull at " + corner + " in " + level.dimension().location() + ": " + level.getBlockState(corner));
        h.assertTrue(
                level.getBlockState(corner.offset(THRUSTER)).is(ExpeditionBlocks.GAS_THRUSTER.get()),
                "no thruster at " + corner.offset(THRUSTER));
        h.assertTrue(level.getBlockState(corner.offset(TANK)).is(TestGasTanks.TANK), "no tank");
        computer(h, level, corner);
    }

    // ---- The cabin's air ----------------------------------------------------------------

    private static BlockPos middle(BlockPos corner) {
        return corner.offset(SIDE / 2, SIDE / 2, SIDE / 2);
    }

    /** A little carbon dioxide, which makes the cabin a zone if it isn't one yet. */
    private static CompletableFuture<MutationResult> seed(ServerLevel level, BlockPos corner) {
        return GasMutations.add(
                level, Vec3.atCenterOf(middle(corner)), new GasParcel(Map.of(CO2, 0.5), 288.15), SOURCE);
    }

    /** The cabin's zone once it is sealed, its 27 cells and the carbon dioxide in it; throws until then. */
    private static ZoneInfo sealed(GameTestHelper h, ServerLevel level, BlockPos corner, Run run) {
        h.assertTrue(run.fill.isDone(), "the gas hasn't landed");
        if (run.fill.join().outcome() != MutationOutcome.ZONE) {
            run.fill = seed(level, corner);
            throw new GameTestAssertException("the cabin isn't a zone yet");
        }
        ZoneInfo zone = zone(h, level, corner);
        h.assertTrue(zone.cellCount() == CELLS, "the cabin has " + zone.cellCount() + " cells");
        h.assertTrue(
                zone.mixture().moles(CO2) >= 0.5,
                "the cabin's mix is " + zone.mixture().moles());
        return zone;
    }

    private static ZoneInfo zone(GameTestHelper h, ServerLevel level, BlockPos corner) {
        ZoneInfo zone =
                Atmospheres.zoneAt(level, Vec3.atCenterOf(middle(corner))).orElse(null);
        h.assertTrue(
                zone != null && zone.enclosed() && !zone.paused(),
                "the cabin in " + level.dimension().location() + " isn't sealed: " + zone);
        return zone;
    }

    /** The cabin holds what it held: its cells, each gas's moles and its temperature. */
    private static void sameAir(GameTestHelper h, ZoneInfo before, ZoneInfo after, String where) {
        h.assertTrue(after.cellCount() == before.cellCount(), where + ": " + after.cellCount() + " cells");
        Map<ResourceLocation, Double> was = before.mixture().moles();
        Map<ResourceLocation, Double> is = after.mixture().moles();
        h.assertTrue(is.keySet().equals(was.keySet()), where + ": the gases are " + is.keySet() + ", not " + was);
        was.forEach((gas, n) -> {
            double m = is.get(gas);
            h.assertTrue(Math.abs(m - n) <= 1e-9 * Math.max(1, n), where + ": " + gas + " was " + n + " mol, is " + m);
        });
        double t0 = before.mixture().temperature();
        double t1 = after.mixture().temperature();
        h.assertTrue(Math.abs(t1 - t0) <= 1e-9 * t0, where + ": the temperature was " + t0 + " K, is " + t1);
    }

    /** Throws until the cabin's air has arrived with the ship and is a sealed zone again. */
    private static void settled(GameTestHelper h, ServerLevel level, Flight flight) {
        BlockPos corner = flight.result().join().origin().orElseThrow();
        h.assertFalse(Relocations.isMoving(level, middle(corner)), "the cabin's air hasn't arrived");
        zone(h, level, corner);
    }

    /** Throws until a flight is over, and then unless the ship arrived. */
    static void landed(GameTestHelper h, Flight flight) {
        // A sequence goes on after a step that failed, and anything but a failed assertion stops the server.
        h.assertTrue(flight != null, "the ship was never launched");
        h.assertTrue(flight.result().isDone(), "the flight is " + flight.state());
        Flight.Result result = flight.result().join();
        h.assertTrue(result.arrived(), "the flight ended " + result);
    }

    // ---- Helpers ------------------------------------------------------------------------

    static ServerLevel level(GameTestHelper h, ResourceKey<Level> dimension) {
        ServerLevel level = h.getLevel().getServer().getLevel(dimension);
        if (level == null) {
            throw new GameTestAssertException("no " + dimension.location());
        }
        return level;
    }

    /** Loads the chunks around a box and keeps them loaded; throws until their entities have loaded. */
    static void hold(GameTestHelper h, ServerLevel level, BoundingBox box) {
        for (int x = (box.minX() - 1) >> 4; x <= (box.maxX() + 1) >> 4; x++) {
            for (int z = (box.minZ() - 1) >> 4; z <= (box.maxZ() + 1) >> 4; z++) {
                ChunkPos c = new ChunkPos(x, z);
                level.getChunkSource().addRegionTicket(HELD, c, 2, c);
                level.getChunk(x, z);
                h.assertTrue(
                        level.areEntitiesLoaded(c.toLong()),
                        "entities aren't loaded yet in " + c + " of "
                                + level.dimension().location());
            }
        }
    }

    /** Force-loads a box's chunks, or lets them go, so a level nobody is in keeps ticking its air. */
    private static void force(ServerLevel level, BoundingBox box, boolean forced) {
        for (int x = (box.minX() - 1) >> 4; x <= (box.maxX() + 1) >> 4; x++) {
            for (int z = (box.minZ() - 1) >> 4; z <= (box.maxZ() + 1) >> 4; z++) {
                level.setChunkForced(x, z, forced);
            }
        }
    }

    /**
     * Takes every block out of a box, quietly. A computer's cabin pins come off first, as they would
     * if it were broken, so the cabin left open doesn't stay a zone.
     */
    static void wipe(ServerLevel level, BoundingBox box) {
        for (BlockPos p :
                BlockPos.betweenClosed(box.minX(), box.minY(), box.minZ(), box.maxX(), box.maxY(), box.maxZ())) {
            LevelChunk chunk = level.getChunkAt(p);
            if (chunk.getBlockEntity(p) instanceof ShuttleComputerBlockEntity computer) {
                ZonePins.unpin(level, computer.airOwner());
            }
            QuietBlocks.takeBlockEntity(level, chunk, p);
            QuietBlocks.set(level, chunk, p, Blocks.AIR.defaultBlockState());
        }
    }
}
