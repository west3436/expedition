package io.github.west3436.expedition.mover;

import io.github.west3436.expedition.planet.NativeAir;
import io.github.west3436.zas.api.event.HazardTickEvent;
import net.minecraft.server.level.ServerLevel;
import net.neoforged.bus.api.IEventBus;

/**
 * Spares the people aboard the air of the place they arrive in until their cabin's air is there too.
 *
 * <p>A move over several ticks sets people down with their deck (#128), but ZAS³ brings the cabin's
 * air only once the last block has arrived. Until then it samples the destination as the open air it
 * was: a vacuum at 2.7 K in Space and in transit. One of its checks in that time would charge them
 * for up to two seconds of it. So while a move is setting blocks down, this cancels every hazard of
 * the air in its destination box. Once the hand-over is told that the ship has arrived, ZAS³ itself
 * holds its checks there until the air has landed.
 *
 * <p>Cancelling deals no damage. The air meter is ZAS³'s own and may still dip for a moment.
 */
final class ArrivalAir {
    private ArrivalAir() {}

    /**
     * Listens on the game bus.
     *
     * @param gameBus NeoForge's game event bus
     */
    static void register(IEventBus gameBus) {
        gameBus.addListener(ArrivalAir::onHazardTick);
    }

    private static void onHazardTick(HazardTickEvent event) {
        if (NativeAir.ofTheAir(event.hazard())
                && event.entity().level() instanceof ServerLevel level
                && ShipMover.isArriving(level, event.entity().blockPosition())) {
            event.setCanceled(true);
        }
    }
}
