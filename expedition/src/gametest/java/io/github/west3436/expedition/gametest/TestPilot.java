package io.github.west3436.expedition.gametest;

import io.github.west3436.expedition.ship.ComputerActionPayload;
import io.github.west3436.expedition.ship.ComputerActionPayload.Action;
import io.github.west3436.expedition.ship.ComputerStatusPayload;
import io.github.west3436.expedition.ship.ShipBox;
import io.github.west3436.expedition.ship.ShipComputers;
import io.github.west3436.expedition.ship.ShuttleComputerBlockEntity;
import io.github.west3436.ss13.testkit.ListeningPlayer;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/**
 * A player at a Shuttle Computer, who sends what its window's buttons would and keeps the answers.
 *
 * <p>It is a class of its own so that no test class names {@link ListeningPlayer} in a method: the
 * dev client reads the test classes' methods too, without the test kit, and wouldn't start.
 */
final class TestPilot {
    /** What it names a ship. */
    static final String NAME = "Heron";

    /** The box it sets. */
    static final ShipBox BOX = new ShipBox(1, 2, 3, 4, 5, 0);

    private final GameTestHelper h;
    private final ShuttleComputerBlockEntity computer;
    private final ListeningPlayer listener;

    private TestPilot(GameTestHelper h, ShuttleComputerBlockEntity computer) {
        this.h = h;
        this.computer = computer;
        this.listener = ListeningPlayer.at(
                h.getLevel(), Vec3.atBottomCenterOf(computer.getBlockPos().north()));
    }

    /** A new player standing at a computer. */
    static TestPilot beside(GameTestHelper h, ShuttleComputerBlockEntity computer) {
        return new TestPilot(h, computer);
    }

    ServerPlayer player() {
        return listener.player();
    }

    /** Sends what the window's button would, and returns the answer. */
    ComputerStatusPayload ask(Action action) {
        int before = listener.payloads(ComputerStatusPayload.class).size();
        ShipComputers.handle(player(), new ComputerActionPayload(computer.getBlockPos(), action, NAME, BOX));
        h.assertTrue(listener.payloads(ComputerStatusPayload.class).size() == before + 1, "no one answer to " + action);
        return last();
    }

    /** The last status it was sent. */
    ComputerStatusPayload last() {
        List<ComputerStatusPayload> sent = listener.payloads(ComputerStatusPayload.class);
        h.assertFalse(sent.isEmpty(), "the player was sent no status");
        return sent.getLast();
    }

    /** Sends an action that must be refused, for a reason. */
    void refused(Action action, String why) {
        h.assertValueEqual(key(ask(action)), why, "the answer to " + action);
    }

    /** Renames the ship, sets its box and fits it, each of which must do what it says. */
    void changesTheShip() {
        h.assertTrue(ask(Action.RENAME).mayChange(), "the window is blocked");
        h.assertValueEqual(computer.name(), NAME, "the name");
        ask(Action.SET_BOX);
        h.assertValueEqual(computer.box(), BOX, "the box");
        h.assertValueEqual(key(ask(Action.FIT)), "expedition.shuttle_computer.fit.done", "what the fit says");
        h.assertValueEqual(computer.box(), ShipBox.CONSOLE, "the box fitted to the computer alone");
    }

    /** Uses an item on a block, as a click with it in the main hand does. */
    void useOn(ItemStack item, BlockPos pos) {
        ServerPlayer player = player();
        player.setItemInHand(InteractionHand.MAIN_HAND, item);
        player.gameMode.useItemOn(
                player,
                player.serverLevel(),
                item,
                InteractionHand.MAIN_HAND,
                new BlockHitResult(Vec3.atCenterOf(pos), Direction.UP, pos, false));
    }

    /** The key of an answer's notice, or "" without one. */
    private static String key(ComputerStatusPayload status) {
        return status.notice()
                .map(notice -> notice.getContents() instanceof TranslatableContents t ? t.getKey() : "")
                .orElse("");
    }
}
