package io.github.west3436.expedition.gametest;

import io.github.west3436.ss13.testkit.ListeningPlayer;
import java.util.List;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

/**
 * A player aboard a ship that a test moves, who keeps where the server sent them.
 *
 * <p>It wraps SS13 Framework's test kit, which only the GameTest run has on its classpath. A dev
 * client reads the methods of every {@code @GameTestHolder} class, lambdas included, and can't start
 * if one names a class of the kit, so the tests name this one.
 */
final class TestPassenger {
    private final ListeningPlayer listening;

    private TestPassenger(ListeningPlayer listening) {
        this.listening = listening;
    }

    /** A new survival player standing in a level, as one who had joined it. */
    static TestPassenger at(ServerLevel level, Vec3 pos) {
        TestPassenger passenger = new TestPassenger(ListeningPlayer.client(level, pos, false));
        level.addNewPlayer(passenger.player());
        return passenger;
    }

    ServerPlayer player() {
        return listening.player();
    }

    /** Every place the server has told the player's client to be. */
    List<Vec3> sentTo() {
        return listening.packets(ClientboundPlayerPositionPacket.class).stream()
                .map(p -> new Vec3(p.getX(), p.getY(), p.getZ()))
                .toList();
    }

    void leave() {
        player().serverLevel().removePlayerImmediately(player(), Entity.RemovalReason.DISCARDED);
    }
}
