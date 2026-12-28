package io.github.west3436.expedition.gametest;

import io.github.west3436.expedition.ExpeditionMod;
import io.github.west3436.expedition.flight.Flight;
import io.github.west3436.expedition.flight.FlightOrder;
import io.github.west3436.expedition.flight.Flights;
import io.github.west3436.expedition.registry.ExpeditionBlocks;
import io.github.west3436.expedition.ship.ComputerActionPayload.Action;
import io.github.west3436.expedition.ship.ComputerStatusPayload;
import io.github.west3436.expedition.ship.ShipBox;
import io.github.west3436.expedition.ship.ShipComputers;
import io.github.west3436.expedition.ship.ShuttleComputerBlockEntity;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DirectionalBlock;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

/**
 * Who may change a ship (#133): its owner and operators may rename it, set its box and fit it, and
 * no one may change its box while it counts down to launch. Each test sends what a client's window
 * would, so it is the server that refuses.
 */
@GameTestHolder(ExpeditionMod.MOD_ID)
@PrefixGameTestTemplate(false)
public final class ShipRightsTests {
    private static final BlockPos COMPUTER = new BlockPos(2, 2, 2);
    private static final ResourceLocation OVERWORLD = ResourceLocation.fromNamespaceAndPath("expedition", "overworld");
    private static final ResourceLocation H2 = ResourceLocation.fromNamespaceAndPath("zas", "hydrogen");
    private static final ResourceLocation O2 = ResourceLocation.fromNamespaceAndPath("zas", "oxygen");

    private ShipRightsTests() {}

    /** A stranger's rename, box and Fit change nothing and say why, but their window still opens. */
    @GameTest(template = "empty")
    public static void a_stranger_may_not_change_a_ship(GameTestHelper h) {
        ShuttleComputerBlockEntity computer = ship(h);
        computer.setOwner(UUID.randomUUID(), "Pilot");
        TestPilot stranger = TestPilot.beside(h, computer);
        ShipBox before = computer.box();

        ShipComputers.open(stranger.player(), h.getLevel(), computer);
        h.assertFalse(stranger.last().mayChange(), "the window says a stranger may change the ship");

        stranger.refused(Action.RENAME, ShipComputers.RENAME_NOT_OWNER);
        stranger.refused(Action.SET_BOX, ShipComputers.BOX_NOT_OWNER);
        stranger.refused(Action.FIT, ShipComputers.BOX_NOT_OWNER);
        h.assertValueEqual(computer.name(), "Kestrel", "the ship's name");
        h.assertValueEqual(computer.box(), before, "the ship's box");

        ComputerStatusPayload refreshed = stranger.ask(Action.REFRESH);
        h.assertTrue(refreshed.notice().isEmpty(), "a stranger's refresh says " + refreshed.notice());
        h.succeed();
    }

    /** The owner may rename the ship, set its box and fit it. */
    @GameTest(template = "empty")
    public static void the_owner_may_change_a_ship(GameTestHelper h) {
        ShuttleComputerBlockEntity computer = ship(h);
        TestPilot owner = TestPilot.beside(h, computer);
        computer.setOwner(owner.player().getUUID(), "Pilot");
        owner.changesTheShip();
        h.succeed();
    }

    /** So may an operator who doesn't own it, and no longer once they aren't one. */
    @GameTest(template = "empty")
    public static void an_operator_may_change_a_ship(GameTestHelper h) {
        ShuttleComputerBlockEntity computer = ship(h);
        computer.setOwner(UUID.randomUUID(), "Pilot");
        TestPilot operator = TestPilot.beside(h, computer);
        PlayerList players = h.getLevel().getServer().getPlayerList();
        players.op(operator.player().getGameProfile());
        try {
            operator.changesTheShip();
        } finally {
            players.deop(operator.player().getGameProfile());
        }
        operator.refused(Action.RENAME, ShipComputers.RENAME_NOT_OWNER);
        h.succeed();
    }

    /**
     * A computer no one owns, as a command places it or a save without an owner loads it, is the first
     * user's: they may change the ship, and the next player may not.
     */
    @GameTest(template = "empty")
    public static void a_computer_with_no_owner_is_its_first_users(GameTestHelper h) {
        ServerLevel level = h.getLevel();
        ShuttleComputerBlockEntity computer = ship(h);
        h.assertTrue(computer.owner().isEmpty(), "a computer no one placed has an owner");
        TestPilot first = TestPilot.beside(h, computer);
        TestPilot second = TestPilot.beside(h, computer);
        BlockPos pos = computer.getBlockPos();

        level.getBlockState(pos).useWithoutItem(level, first.player(), hit(pos));
        h.assertValueEqual(computer.owner(), Optional.of(first.player().getUUID()), "the owner");
        h.assertTrue(first.last().open() && first.last().mayChange(), "the first user's window is blocked");
        level.getBlockState(pos).useWithoutItem(level, second.player(), hit(pos));
        h.assertValueEqual(computer.owner(), Optional.of(first.player().getUUID()), "the owner after a second user");
        h.assertFalse(second.last().mayChange(), "the second user may change the ship");
        first.changesTheShip();
        h.succeed();
    }

    /**
     * A name tag names the ship for its owner only. The computer's lower left block, which keeps the
     * name, takes the tag; a click on the others opens the window.
     */
    @GameTest(template = "empty")
    public static void a_strangers_name_tag_does_not_rename_a_ship(GameTestHelper h) {
        ShuttleComputerBlockEntity computer = ship(h);
        TestPilot owner = TestPilot.beside(h, computer);
        TestPilot stranger = TestPilot.beside(h, computer);
        computer.setOwner(owner.player().getUUID(), "Pilot");
        ItemStack tag = new ItemStack(Items.NAME_TAG, 2);
        tag.set(DataComponents.CUSTOM_NAME, Component.literal(TestPilot.NAME));

        for (BlockPos pos :
                List.of(computer.getBlockPos(), computer.getBlockPos().west().above())) {
            stranger.useOn(tag, pos);
            h.assertValueEqual(computer.name(), "Kestrel", "the name after a stranger's tag on " + pos);
            h.assertTrue(tag.getCount() == 2, "a refused tag was used up");
        }
        owner.useOn(tag, computer.getBlockPos());
        h.assertValueEqual(computer.name(), TestPilot.NAME, "the name after the owner's tag");
        h.succeed();
    }

    /**
     * While a launch counts down not even the owner or an operator may set the box or fit it, though
     * the owner may still rename the ship. Once the countdown is over, here aborted for want of fuel,
     * the box can change again.
     */
    @GameTest(template = "empty", timeoutTicks = 400)
    public static void no_one_changes_the_box_during_a_countdown(GameTestHelper h) {
        ServerLevel level = h.getLevel();
        ShuttleComputerBlockEntity computer = ship(h);
        BlockPos pos = computer.getBlockPos();
        BlockPos tank = pos.south().east();
        level.setBlock(
                pos.south(),
                ExpeditionBlocks.GAS_THRUSTER
                        .get()
                        .defaultBlockState()
                        .setValue(DirectionalBlock.FACING, Direction.SOUTH),
                Block.UPDATE_ALL);
        level.setBlock(tank, TestGasTanks.TANK.defaultBlockState(), Block.UPDATE_ALL);
        TestGasTanks.fill(tank, Map.of(H2, 100.0, O2, 60.0));
        ShipComputers.setBox(computer, new ShipBox(0, 1, 1, 0, 0, 0));
        ShipBox before = computer.box();

        TestPilot owner = TestPilot.beside(h, computer);
        TestPilot operator = TestPilot.beside(h, computer);
        TestPilot stranger = TestPilot.beside(h, computer);
        computer.setOwner(owner.player().getUUID(), "Pilot");
        Flight flight =
                Flights.launch(level, computer, FlightOrder.orbit(OVERWORLD, pos.getX(), pos.getZ()), owner.player());
        h.assertTrue(
                Flights.launching(level, pos),
                "the launch doesn't count down: " + flight.plan().refusal());

        owner.refused(Action.SET_BOX, ShipComputers.BOX_LAUNCHING);
        owner.refused(Action.FIT, ShipComputers.BOX_LAUNCHING);
        h.assertTrue(owner.last().launching(), "the window doesn't say the ship is launching");
        PlayerList players = level.getServer().getPlayerList();
        players.op(operator.player().getGameProfile());
        try {
            operator.refused(Action.SET_BOX, ShipComputers.BOX_LAUNCHING);
            operator.refused(Action.FIT, ShipComputers.BOX_LAUNCHING);
        } finally {
            players.deop(operator.player().getGameProfile());
        }
        stranger.refused(Action.SET_BOX, ShipComputers.BOX_NOT_OWNER);
        h.assertValueEqual(computer.box(), before, "the box during the countdown");
        owner.ask(Action.RENAME);
        h.assertValueEqual(computer.name(), TestPilot.NAME, "the name the owner gave during the countdown");

        TestGasTanks.clear(tank);
        h.succeedWhen(() -> {
            h.assertTrue(flight.result().isDone(), "the countdown isn't over");
            h.assertFalse(flight.result().join().arrived(), "the ship flew with no fuel");
            ComputerStatusPayload status = owner.ask(Action.SET_BOX);
            h.assertFalse(status.launching(), "the window still says the ship is launching");
            h.assertValueEqual(computer.box(), TestPilot.BOX, "the box after the countdown");
        });
    }

    private static BlockHitResult hit(BlockPos pos) {
        return new BlockHitResult(Vec3.atCenterOf(pos), Direction.UP, pos, false);
    }

    // ---- The ship -----------------------------------------------------------------------

    /** A computer with no owner, named Kestrel, in cleared space, as the tests beside it build there too. */
    private static ShuttleComputerBlockEntity ship(GameTestHelper h) {
        for (BlockPos p : BlockPos.betweenClosed(COMPUTER.offset(-2, -1, -1), COMPUTER.offset(2, 2, 2))) {
            h.setBlock(p, Blocks.AIR);
        }
        ShuttleComputerBlockEntity computer = TestComputers.place(h, COMPUTER, Direction.NORTH);
        ShipComputers.rename(computer, "Kestrel");
        return computer;
    }
}
