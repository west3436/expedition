package io.github.west3436.expedition.gametest;

import io.github.west3436.expedition.ExpeditionConfig;
import io.github.west3436.expedition.ExpeditionMod;
import io.github.west3436.expedition.api.planet.Planet;
import io.github.west3436.expedition.api.space.Space;
import io.github.west3436.expedition.flight.Flight;
import io.github.west3436.expedition.flight.FlightOrder;
import io.github.west3436.expedition.flight.FlightRefusal;
import io.github.west3436.expedition.flight.Flights;
import io.github.west3436.expedition.portal.PortalRules;
import io.github.west3436.expedition.ship.ShuttleComputerBlockEntity;
import java.util.List;
import java.util.Optional;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.AfterBatch;
import net.minecraft.gametest.framework.BeforeBatch;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.fml.LogicalSide;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

/**
 * Ships fly to the Nether only where the server turns it on ({@code flights.nether}), with the ship
 * of {@link FlightTests}. The other tests run with it on, so these have batches of their own, which
 * put it back when they are done, whether or not the tests pass.
 */
@GameTestHolder(ExpeditionMod.MOD_ID)
@PrefixGameTestTemplate(false)
public final class NetherFlightTests {
    /** Flights to the Nether are off for the whole batch. */
    private static final String OFF = "nether_flights_off";

    /** The one test here turns them on and off itself. */
    private static final String TURNED = "nether_flights_turned";

    private static final ResourceLocation OVERWORLD = id("overworld");
    private static final ResourceLocation NETHER = id("the_nether");

    private NetherFlightTests() {}

    /**
     * Turns flights to the Nether off for their batch.
     *
     * @param level the tests' level
     */
    @BeforeBatch(batch = OFF)
    public static void turnOff(ServerLevel level) {
        FlightTests.shortTrips(false);
    }

    /**
     * Turns them on again after it.
     *
     * @param level the tests' level
     */
    @AfterBatch(batch = OFF)
    public static void turnOn(ServerLevel level) {
        FlightTests.shortTrips(true);
    }

    /**
     * Turns them on again after the test that turns them off itself.
     *
     * @param level the test's level
     */
    @AfterBatch(batch = TURNED)
    public static void turnOnAgain(ServerLevel level) {
        FlightTests.shortTrips(true);
    }

    /** A server that never touched the setting doesn't let ships fly to the Nether. */
    @GameTest(template = "empty", batch = OFF)
    public static void flights_to_the_nether_are_off_by_default(GameTestHelper h) {
        h.assertFalse(ExpeditionConfig.NETHER_FLIGHTS.getDefault(), "the setting is on by default");
        h.assertFalse(ExpeditionConfig.FLIGHTS.get().nether(), "this server's own settings have it on");
        h.succeed();
    }

    /**
     * With it off, the Nether isn't among the destinations, and a flight to land there or to go into
     * orbit over it is refused before launch. The other planets are as they were.
     */
    @GameTest(template = "empty", batch = OFF, timeoutTicks = FlightTests.TIMEOUT)
    public static void ships_do_not_fly_to_the_nether_when_off(GameTestHelper h) {
        ServerLevel overworld = h.getLevel();
        BlockPos a = FlightTests.area(0);
        h.startSequence()
                .thenWaitUntil(() -> FlightTests.hold(h, overworld, FlightTests.box(a)))
                .thenExecute(() -> {
                    List<ResourceLocation> listed = Flights.destinations(LogicalSide.SERVER).stream()
                            .map(Planet::id)
                            .toList();
                    h.assertFalse(listed.contains(NETHER), "the Nether is listed: " + listed);
                    h.assertTrue(
                            listed.containsAll(List.of(OVERWORLD, id("moon"))), "a planet is missing from " + listed);
                    FlightTests.build(overworld, a);
                    ShuttleComputerBlockEntity computer = FlightTests.computer(h, overworld, a);
                    Optional<String> off = Optional.of(FlightRefusal.PLANET_OFF);
                    for (FlightOrder order : List.of(FlightOrder.land(NETHER, 0, 0), FlightOrder.orbit(NETHER, 0, 0))) {
                        h.assertValueEqual(
                                Flights.plan(overworld, computer, order).refusal(), off, "the plan of " + order);
                        Flight flight = Flights.launch(overworld, computer, order, null);
                        h.assertTrue(flight.result().isDone(), "the launch of " + order + " is counting down");
                        h.assertValueEqual(flight.result().join().refusal(), off, "the launch of " + order);
                    }
                    h.assertTrue(
                            Flights.plan(overworld, computer, FlightOrder.orbit(OVERWORLD, a.getX(), a.getZ()))
                                    .feasible(),
                            "a flight into orbit over the Overworld is refused");
                    clear(overworld, a);
                })
                .thenSucceed();
    }

    /** With it off, a ship that is in the Nether already flies out. */
    @GameTest(template = "empty", batch = OFF, timeoutTicks = FlightTests.TIMEOUT)
    public static void a_ship_in_the_nether_flies_out_when_off(GameTestHelper h) {
        ServerLevel nether = FlightTests.level(h, Level.NETHER);
        // Above the roof, clear of lava.
        BlockPos a = new BlockPos(-2_056, 160, 2_056);
        Flight[] flight = {null};
        h.startSequence()
                .thenWaitUntil(() -> FlightTests.hold(h, nether, FlightTests.box(a)))
                .thenExecute(() -> {
                    FlightTests.build(nether, a);
                    flight[0] = Flights.launch(
                            nether, FlightTests.computer(h, nether, a), FlightOrder.orbit(OVERWORLD, 512, 512), null);
                })
                .thenWaitUntil(() -> FlightTests.landed(h, flight[0]))
                .thenExecute(() -> {
                    BlockPos b = flight[0].result().join().origin().orElseThrow();
                    ServerLevel space = FlightTests.level(h, Space.DIMENSION);
                    FlightTests.assertShip(h, space, b);
                    TestGasTanks.clear(a.offset(FlightTests.TANK));
                    clear(space, b);
                })
                .thenSucceed();
    }

    /** With it off, a player at a Nether portal that is off isn't told that a ship can go instead. */
    @GameTest(template = "empty", batch = OFF, timeoutTicks = FlightTests.TIMEOUT)
    public static void a_nether_portal_does_not_send_players_to_a_ship_when_off(GameTestHelper h) {
        PortalTests.netherPortalIsOff(h, PortalRules.NETHER_OFF);
    }

    /**
     * Turned off while a ship counts down, the launch is called off and the ship stays; turned off
     * while a ship is on its way, the ship still lands.
     */
    @GameTest(template = "empty", batch = TURNED, timeoutTicks = FlightTests.TIMEOUT)
    public static void turning_it_off_stops_a_countdown_but_not_a_flight(GameTestHelper h) {
        ServerLevel overworld = h.getLevel();
        ServerLevel nether = FlightTests.level(h, Level.NETHER);
        BlockPos a = FlightTests.area(0);
        BlockPos site = new BlockPos(-2_056, 0, -2_056);
        int height = FlightTests.box(a).getYSpan();
        int floor = 60;
        FlightOrder order = FlightOrder.land(NETHER, site.getX(), site.getZ());
        Flight[] flight = {null, null};
        h.startSequence()
                .thenWaitUntil(() -> {
                    FlightTests.hold(h, overworld, FlightTests.box(a));
                    FlightTests.hold(h, nether, LandingTests.layers(site, 0, 0));
                })
                .thenExecute(() -> {
                    FlightTests.build(overworld, a);
                    LandingTests.fill(nether, LandingTests.layers(site, floor - 4, 122), Blocks.NETHERRACK);
                    LandingTests.fill(nether, LandingTests.layers(site, floor + 1, floor + height), Blocks.AIR);
                    flight[0] = Flights.launch(overworld, FlightTests.computer(h, overworld, a), order, null);
                    h.assertValueEqual(flight[0].state(), Flight.State.COUNTDOWN, "the first launch");
                    FlightTests.shortTrips(false);
                })
                .thenWaitUntil(() -> h.assertTrue(
                        flight[0] != null && flight[0].result().isDone(), "the first launch is still counting down"))
                .thenExecute(() -> {
                    h.assertValueEqual(
                            flight[0].result().join().refusal(),
                            Optional.of(FlightRefusal.PLANET_OFF),
                            "the first launch");
                    FlightTests.assertShip(h, overworld, a);
                    FlightTests.shortTrips(true);
                    flight[1] = Flights.launch(overworld, FlightTests.computer(h, overworld, a), order, null);
                })
                .thenWaitUntil(() -> h.assertTrue(
                        flight[1] != null && flight[1].state() == Flight.State.IN_TRANSIT,
                        "the second launch isn't in transit"))
                .thenExecute(() -> FlightTests.shortTrips(false))
                .thenWaitUntil(() -> FlightTests.landed(h, flight[1]))
                .thenExecute(() -> {
                    Flight.Result result = flight[1].result().join();
                    h.assertValueEqual(result.level(), Optional.of(Level.NETHER), "where the ship arrived");
                    BlockPos b = result.origin().orElseThrow();
                    h.assertValueEqual(b.getY(), floor + 1, "the height it landed at");
                    FlightTests.assertShip(h, nether, b);
                    TestGasTanks.clear(a.offset(FlightTests.TANK));
                    clear(nether, b);
                })
                .thenSucceed();
    }

    /** Takes a ship away, with the gas its tank keeps by position. */
    private static void clear(ServerLevel level, BlockPos corner) {
        TestGasTanks.clear(corner.offset(FlightTests.TANK));
        FlightTests.wipe(level, FlightTests.box(corner));
    }

    private static ResourceLocation id(String path) {
        return ResourceLocation.fromNamespaceAndPath(ExpeditionMod.MOD_ID, path);
    }
}
