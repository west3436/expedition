package io.github.west3436.expedition.gametest;

import com.mojang.authlib.GameProfile;
import io.github.west3436.expedition.ExpeditionMod;
import io.github.west3436.expedition.api.space.Space;
import io.github.west3436.expedition.flight.Flight;
import io.github.west3436.expedition.flight.FlightOrder;
import io.github.west3436.expedition.flight.FlightPlan;
import io.github.west3436.expedition.flight.Flights;
import io.github.west3436.expedition.mover.MoveRefusal;
import io.github.west3436.expedition.mover.MoveRequest;
import io.github.west3436.expedition.mover.ShipMover;
import io.github.west3436.expedition.ship.ShuttleComputerBlockEntity;
import io.github.west3436.ss13.testkit.ListeningPlayer;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoublePlantBlock;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.common.util.FakePlayerFactory;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;
import org.jetbrains.annotations.Nullable;

/**
 * Where a flight may land, and for whom, with the ship of {@link FlightTests}.
 *
 * <p>Each test builds in an area of its own, in rows north of {@link FlightTests}', and clears it
 * when done.
 */
@GameTestHolder(ExpeditionMod.MOD_ID)
@PrefixGameTestTemplate(false)
public final class LandingTests {
    private static final String BATCH = "landings";

    private static final ResourceLocation OVERWORLD = ResourceLocation.fromNamespaceAndPath("expedition", "overworld");

    private static final ResourceLocation BOUNDED = TestPlanetBorders.BOUNDED.location();

    /** The pilot the claimed site is claimed against. */
    private static final GameProfile CLAIMED_PILOT =
            new GameProfile(UUID.fromString("6f1c3a52-31a0-4c5e-9d0e-31a7c1a1e130"), "expedition_claimed_pilot");

    /** How far east of its ship each test's landing site is. */
    private static final int EAST = 64;

    /** The land the stand-in claim mod keeps each player out of, by the player's id. */
    private static final Map<UUID, Claim> CLAIMS = new ConcurrentHashMap<>();

    private static boolean listening;

    private LandingTests() {}

    // ---- A pilot who has left -----------------------------------------------------------

    /**
     * A pilot who logs off during the countdown is still who the ship lands for (#132): it lifts off
     * without them, and a site claimed against them refuses it, so it goes into orbit.
     */
    @GameTest(template = "empty", batch = BATCH, timeoutTicks = FlightTests.TIMEOUT)
    public static void a_claim_refuses_the_landing_of_a_pilot_who_logged_off(GameTestHelper h) {
        ServerLevel overworld = h.getLevel();
        BlockPos a = area(0);
        BlockPos site = site(a);
        Flight[] flight = {null};
        UUID[] pilot = {null};
        h.startSequence()
                .thenWaitUntil(() -> {
                    FlightTests.hold(h, overworld, FlightTests.box(a));
                    FlightTests.hold(h, overworld, column(overworld, site));
                })
                .thenExecute(() -> {
                    listen();
                    FlightTests.build(overworld, a);
                    flight[0] = Leaver.launchAndLeave(
                            h, overworld, a, FlightOrder.land(OVERWORLD, site.getX(), site.getZ()));
                    pilot[0] = FlightTests.computer(h, overworld, a).owner().orElseThrow();
                })
                .thenWaitUntil(() -> h.assertTrue(
                        flight[0].state() == Flight.State.IN_TRANSIT, "the flight is " + flight[0].state()))
                .thenExecute(() -> CLAIMS.put(pilot[0], new Claim(Level.OVERWORLD, column(overworld, site), true)))
                .thenWaitUntil(() -> FlightTests.landed(h, flight[0]))
                .thenExecute(() -> {
                    CLAIMS.remove(pilot[0]);
                    Flight.Result result = flight[0].result().join();
                    h.assertValueEqual(
                            result.landingRefusal(), Optional.of(MoveRefusal.CLAIMED), "why the ship didn't land");
                    h.assertValueEqual(result.level(), Optional.of(Space.DIMENSION), "where the ship arrived");
                    TestGasTanks.clear(a.offset(FlightTests.TANK));
                    FlightTests.wipe(
                            FlightTests.level(h, Space.DIMENSION),
                            FlightTests.box(result.origin().orElseThrow()));
                })
                .thenSucceed();
    }

    /**
     * The same at departure: land claimed against a pilot who logged off during the countdown keeps
     * the ship on it.
     */
    @GameTest(template = "empty", batch = BATCH, timeoutTicks = FlightTests.TIMEOUT)
    public static void a_claim_refuses_the_departure_of_a_pilot_who_logged_off(GameTestHelper h) {
        ServerLevel overworld = h.getLevel();
        BlockPos a = area(1);
        Flight[] flight = {null};
        UUID[] pilot = {null};
        h.startSequence()
                .thenWaitUntil(() -> FlightTests.hold(h, overworld, FlightTests.box(a)))
                .thenExecute(() -> {
                    listen();
                    FlightTests.build(overworld, a);
                    flight[0] =
                            Leaver.launchAndLeave(h, overworld, a, FlightOrder.orbit(OVERWORLD, a.getX(), a.getZ()));
                    pilot[0] = FlightTests.computer(h, overworld, a).owner().orElseThrow();
                    CLAIMS.put(pilot[0], new Claim(Level.OVERWORLD, FlightTests.box(a), false));
                })
                .thenWaitUntil(() -> h.assertTrue(flight[0].result().isDone(), "the flight is " + flight[0].state()))
                .thenExecute(() -> {
                    CLAIMS.remove(pilot[0]);
                    h.assertValueEqual(
                            flight[0].result().join().refusal(), Optional.of(MoveRefusal.CLAIMED), "why it stayed");
                    FlightTests.assertShip(h, overworld, a);
                    TestGasTanks.clear(a.offset(FlightTests.TANK));
                    FlightTests.wipe(overworld, FlightTests.box(a));
                })
                .thenSucceed();
    }

    /**
     * A pilot who leaves. It is a class of its own because a dev client loads this one, for its tests,
     * without the test kit.
     */
    private static final class Leaver {
        /** Launches a ship for its owner, a player who is online, and who logs off as it counts down. */
        static Flight launchAndLeave(GameTestHelper h, ServerLevel level, BlockPos corner, FlightOrder order) {
            ListeningPlayer pilot = ListeningPlayer.client(level, Vec3.atCenterOf(corner.above(16)), false);
            UUID id = pilot.player().getUUID();
            ShuttleComputerBlockEntity computer = FlightTests.computer(h, level, corner);
            computer.setOwner(id, pilot.player().getGameProfile().getName());
            Flight flight;
            pilot.join();
            try {
                flight = Flights.launch(level, computer, order, pilot.player());
            } finally {
                pilot.leave();
            }
            h.assertValueEqual(flight.state(), Flight.State.COUNTDOWN, "the launched flight's state");
            h.assertTrue(level.getServer().getPlayerList().getPlayer(id) == null, "the pilot is still online");
            return flight;
        }
    }

    // ---- What stands on the site --------------------------------------------------------

    /**
     * Small natural plants don't keep a ship off its site, and it lands on them (#130): a poppy, a
     * sapling and a sunflower, both halves, are gone without drops.
     */
    @GameTest(template = "empty", batch = BATCH, timeoutTicks = FlightTests.TIMEOUT)
    public static void a_ship_lands_on_flowers_and_saplings_and_crushes_them(GameTestHelper h) {
        ServerLevel overworld = h.getLevel();
        BlockPos a = area(2);
        BlockPos site = site(a);
        FlightOrder order = FlightOrder.land(OVERWORLD, site.getX(), site.getZ());
        Flight[] flight = {null};
        h.startSequence()
                .thenWaitUntil(() -> {
                    FlightTests.hold(h, overworld, FlightTests.box(a));
                    FlightTests.hold(h, overworld, column(overworld, site));
                })
                .thenExecute(() -> {
                    FlightTests.build(overworld, a);
                    BlockPos on = ground(overworld, site).above();
                    overworld.setBlock(on, Blocks.POPPY.defaultBlockState(), Block.UPDATE_CLIENTS);
                    overworld.setBlock(on.east(), Blocks.OAK_SAPLING.defaultBlockState(), Block.UPDATE_CLIENTS);
                    DoublePlantBlock.placeAt(
                            overworld, Blocks.SUNFLOWER.defaultBlockState(), on.west(), Block.UPDATE_CLIENTS);
                    ShuttleComputerBlockEntity computer = FlightTests.computer(h, overworld, a);
                    FlightPlan plan = Flights.plan(overworld, computer, order);
                    h.assertTrue(plan.feasible(), "the plants refuse the landing: " + plan.refusal());
                    h.assertValueEqual(plan.origin().getY(), on.getY(), "the ship's lowest layer");
                    assertAsTheArrival(h, overworld, a, plan);
                    flight[0] = Flights.launch(overworld, computer, order, null);
                })
                .thenWaitUntil(() -> FlightTests.landed(h, flight[0]))
                .thenExecute(() -> {
                    Flight.Result result = flight[0].result().join();
                    h.assertValueEqual(result.landingRefusal(), Optional.empty(), "why the ship didn't land");
                    BlockPos b = result.origin().orElseThrow();
                    FlightTests.assertShip(h, overworld, b);
                    h.assertTrue(
                            overworld
                                    .getEntitiesOfClass(
                                            ItemEntity.class,
                                            AABB.of(FlightTests.box(b)).inflate(4))
                                    .isEmpty(),
                            "the crushed plants dropped something");
                    TestGasTanks.clear(a.offset(FlightTests.TANK));
                    FlightTests.wipe(overworld, FlightTests.box(b));
                })
                .thenSucceed();
    }

    /**
     * What someone put on the site refuses the plan and the launch as the arrival would, with its
     * reason (#130): a torch, a crop and an armour stand. With each gone, the ship may fly.
     */
    @GameTest(template = "empty", batch = BATCH, timeoutTicks = FlightTests.TIMEOUT)
    public static void a_torch_on_the_site_refuses_the_launch(GameTestHelper h) {
        ServerLevel overworld = h.getLevel();
        BlockPos a = area(3);
        BlockPos site = site(a);
        FlightOrder order = FlightOrder.land(OVERWORLD, site.getX(), site.getZ());
        h.startSequence()
                .thenWaitUntil(() -> {
                    FlightTests.hold(h, overworld, FlightTests.box(a));
                    FlightTests.hold(h, overworld, column(overworld, site));
                })
                .thenExecute(() -> {
                    FlightTests.build(overworld, a);
                    ShuttleComputerBlockEntity computer = FlightTests.computer(h, overworld, a);
                    BlockPos on = ground(overworld, site).above();
                    for (Block block : new Block[] {Blocks.TORCH, Blocks.WHEAT}) {
                        overworld.setBlock(on, block.defaultBlockState(), Block.UPDATE_CLIENTS);
                        assertRefused(h, overworld, a, order, MoveRefusal.BLOCKED);
                        overworld.setBlock(on, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
                    }
                    ArmorStand stand = EntityType.ARMOR_STAND.create(overworld);
                    stand.moveTo(on.getX() + 0.5, on.getY(), on.getZ() + 0.5, 0, 0);
                    overworld.addFreshEntity(stand);
                    assertRefused(h, overworld, a, order, MoveRefusal.BLOCKED);
                    stand.discard();
                    FlightPlan clear = Flights.plan(overworld, computer, order);
                    h.assertTrue(clear.feasible(), "the cleared site is refused: " + clear.refusal());
                    assertAsTheArrival(h, overworld, a, clear);
                    TestGasTanks.clear(a.offset(FlightTests.TANK));
                    FlightTests.wipe(overworld, FlightTests.box(a));
                })
                .thenSucceed();
    }

    /**
     * A landing any part of which is outside the world border is refused as the arrival would refuse
     * it (#130), on a planet with a border of its own and at the Overworld's far edge, without
     * generating what is out there.
     */
    @GameTest(template = "empty", batch = BATCH, timeoutTicks = FlightTests.TIMEOUT)
    public static void a_site_outside_the_border_refuses_the_launch(GameTestHelper h) {
        ServerLevel overworld = h.getLevel();
        ServerLevel bounded = FlightTests.level(h, TestPlanetBorders.BOUNDED);
        BlockPos a = area(4);
        h.startSequence()
                .thenWaitUntil(() -> FlightTests.hold(h, overworld, FlightTests.box(a)))
                .thenExecute(() -> {
                    FlightTests.build(overworld, a);
                    ShuttleComputerBlockEntity computer = FlightTests.computer(h, overworld, a);
                    int r = FlightTests.SIDE / 2;
                    int edge = (int) bounded.getWorldBorder().getMaxX();
                    int z = (int) bounded.getWorldBorder().getCenterZ();
                    // The ship's last column is the border's, then one past it.
                    FlightPlan in = Flights.plan(overworld, computer, FlightOrder.land(BOUNDED, edge - 1 - r, z));
                    h.assertFalse(
                            in.refusal().equals(Optional.of(MoveRefusal.OUTSIDE_BORDER)),
                            "a site inside the border is refused as outside it");
                    assertRefused(h, overworld, a, FlightOrder.land(BOUNDED, edge - r, z), MoveRefusal.OUTSIDE_BORDER);
                    for (int x : new int[] {29_999_999, Integer.MAX_VALUE, Integer.MIN_VALUE}) {
                        assertRefused(h, overworld, a, FlightOrder.land(OVERWORLD, x, z), MoveRefusal.OUTSIDE_BORDER);
                    }
                    h.assertTrue(
                            overworld.getChunkSource().getChunkNow(29_999_999 >> 4, z >> 4) == null,
                            "the plan generated a chunk outside the border");
                    TestGasTanks.clear(a.offset(FlightTests.TANK));
                    FlightTests.wipe(overworld, FlightTests.box(a));
                })
                .thenSucceed();
    }

    /**
     * A site claimed against the pilot refuses the plan and the launch before any countdown (#130),
     * and nobody else's: a launch no player asked for has no claim check.
     */
    @GameTest(template = "empty", batch = BATCH, timeoutTicks = FlightTests.TIMEOUT)
    public static void a_claimed_site_refuses_the_launch(GameTestHelper h) {
        ServerLevel overworld = h.getLevel();
        BlockPos a = area(5);
        BlockPos site = site(a);
        FlightOrder order = FlightOrder.land(OVERWORLD, site.getX(), site.getZ());
        h.startSequence()
                .thenWaitUntil(() -> {
                    FlightTests.hold(h, overworld, FlightTests.box(a));
                    FlightTests.hold(h, overworld, column(overworld, site));
                })
                .thenExecute(() -> {
                    listen();
                    FlightTests.build(overworld, a);
                    ShuttleComputerBlockEntity computer = FlightTests.computer(h, overworld, a);
                    ServerPlayer pilot = FakePlayerFactory.get(overworld, CLAIMED_PILOT);
                    computer.setOwner(pilot.getUUID(), pilot.getGameProfile().getName());
                    CLAIMS.put(pilot.getUUID(), new Claim(Level.OVERWORLD, column(overworld, site), true));
                    try {
                        h.assertValueEqual(
                                Flights.plan(overworld, computer, order, pilot).refusal(),
                                Optional.of(MoveRefusal.CLAIMED),
                                "the pilot's plan");
                        Flight flight = Flights.launch(overworld, computer, order, pilot);
                        h.assertTrue(flight.result().isDone(), "the launch is counting down");
                        h.assertValueEqual(
                                flight.result().join().refusal(), Optional.of(MoveRefusal.CLAIMED), "the launch");
                        FlightPlan nobodys = Flights.plan(overworld, computer, order);
                        h.assertTrue(nobodys.feasible(), "a plan with no pilot is refused: " + nobodys.refusal());
                    } finally {
                        CLAIMS.remove(pilot.getUUID());
                    }
                    TestGasTanks.clear(a.offset(FlightTests.TANK));
                    FlightTests.wipe(overworld, FlightTests.box(a));
                })
                .thenSucceed();
    }

    /** A ship's plan and launch are both refused, before any countdown, for the reason given. */
    private static void assertRefused(
            GameTestHelper h, ServerLevel level, BlockPos corner, FlightOrder order, String code) {
        ShuttleComputerBlockEntity computer = FlightTests.computer(h, level, corner);
        FlightPlan plan = Flights.plan(level, computer, order);
        h.assertValueEqual(plan.refusal(), Optional.of(code), "the plan of " + order);
        if (plan.destination().isPresent()) {
            assertAsTheArrival(h, level, corner, plan);
        }
        Flight flight = Flights.launch(level, computer, order, null);
        h.assertTrue(flight.result().isDone(), "the launch of " + order + " is counting down");
        h.assertValueEqual(flight.result().join().refusal(), Optional.of(code), "the launch of " + order);
    }

    /** The mover's own checks, at the spot planned, give the plan's answer. */
    private static void assertAsTheArrival(GameTestHelper h, ServerLevel level, BlockPos corner, FlightPlan plan) {
        MoveRequest arrival = new MoveRequest(
                level,
                FlightTests.box(corner),
                h.getLevel().getServer().getLevel(plan.to().get()),
                plan.origin());
        h.assertValueEqual(ShipMover.dryRun(arrival).refusal(), plan.refusal(), "the arrival's own check");
    }

    // ---- Stand-ins ----------------------------------------------------------------------

    /** One claim of the stand-in claim mod: on breaking, or on placing, inside a box. */
    private record Claim(ResourceKey<Level> level, BoundingBox box, boolean placing) {}

    /** Listens, once, as a claim mod would: cancels a player's events in the land claimed against them. */
    private static void listen() {
        if (listening) {
            return;
        }
        listening = true;
        NeoForge.EVENT_BUS.addListener((BlockEvent.BreakEvent event) -> {
            if (keepsOut(event.getPlayer(), event, false)) {
                event.setCanceled(true);
            }
        });
        NeoForge.EVENT_BUS.addListener((BlockEvent.EntityPlaceEvent event) -> {
            if (keepsOut(event.getEntity(), event, true)) {
                event.setCanceled(true);
            }
        });
    }

    private static boolean keepsOut(@Nullable Entity who, BlockEvent event, boolean placing) {
        Claim claim = who == null ? null : CLAIMS.get(who.getUUID());
        return claim != null
                && claim.placing() == placing
                && ((Level) event.getLevel()).dimension() == claim.level()
                && claim.box().isInside(event.getPos());
    }

    // ---- Places -------------------------------------------------------------------------

    /** A test's area, in rows north of the other flight tests'. */
    private static BlockPos area(int index) {
        return FlightTests.area(index % 8).north(2_048 + 1_024 * (index / 8));
    }

    /** The middle of the landing site east of a ship, at the ship's height. */
    private static BlockPos site(BlockPos corner) {
        return corner.offset(EAST + FlightTests.SIDE / 2, 0, FlightTests.SIDE / 2);
    }

    /** The highest ground at the middle of a landing site. */
    private static BlockPos ground(ServerLevel level, BlockPos site) {
        return level.getHeightmapPos(Heightmap.Types.OCEAN_FLOOR, site).below();
    }

    /** Every block over and under a landing site, up to the ship's height. */
    private static BoundingBox column(ServerLevel level, BlockPos site) {
        int r = FlightTests.SIDE / 2;
        return new BoundingBox(
                site.getX() - r,
                level.getMinBuildHeight(),
                site.getZ() - r,
                site.getX() + r,
                site.getY(),
                site.getZ() + r);
    }
}
