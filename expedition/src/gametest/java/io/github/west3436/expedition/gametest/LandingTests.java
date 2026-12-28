package io.github.west3436.expedition.gametest;

import io.github.west3436.expedition.ExpeditionMod;
import io.github.west3436.expedition.api.space.Space;
import io.github.west3436.expedition.flight.Flight;
import io.github.west3436.expedition.flight.FlightOrder;
import io.github.west3436.expedition.flight.Flights;
import io.github.west3436.expedition.mover.MoveRefusal;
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
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.NeoForge;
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
