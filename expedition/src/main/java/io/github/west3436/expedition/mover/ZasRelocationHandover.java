package io.github.west3436.expedition.mover;

import io.github.west3436.expedition.api.ExpeditionApi;
import io.github.west3436.zas.api.atmosphere.Atmospheres;
import io.github.west3436.zas.api.mutation.SourceId;
import io.github.west3436.zas.api.mutation.ZonePins;
import io.github.west3436.zas.api.relocation.Destination;
import io.github.west3436.zas.api.relocation.RelocationOutcome;
import io.github.west3436.zas.api.relocation.RelocationResult;
import io.github.west3436.zas.api.relocation.RelocationTicket;
import io.github.west3436.zas.api.relocation.Relocations;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import org.jetbrains.annotations.Nullable;

/**
 * The hand-over to ZAS³'s relocation (API-065, ZAS³ 1.2.0's {@link Relocations}), which carries the
 * cabin air of a moved box along: every zone wholly inside the box arrives with the same moles of
 * each gas, the same temperature and the same pins, and nothing breaches or vents on the way. It is
 * the hand-over {@link MoveSettings#DEFAULT} uses.
 *
 * <p>Each step maps one-to-one onto ZAS³'s: {@link #begin} is {@link Relocations#begin}, {@link
 * Ticket#complete} is {@link Relocations#complete} with {@link Destination#offset}, and {@link
 * Ticket#cancel} is {@link Relocations#cancel}. ZAS³ applies a begin at its next atmos tick, so a
 * move waits up to about a second before its first block moves.
 *
 * <p><b>Cabin air.</b> ZAS³ carries zones only, and dissolves a sealed room whose air matches the
 * open air after a minute, so a cabin of plain Overworld air may have no zone when its ship takes
 * off. So before it begins, the hand-over pins every enclosed region of the box ({@link CabinAir}),
 * which forms the missing zones, and waits for the pins to be applied. {@link #INSTANCE} pins under
 * an owner of the move's own and takes the pins off once the move is over. {@link #keeping} pins
 * under an owner it is given and leaves the pins on: a ship's cabin keeps its zone wherever it
 * lands, until the owner unpins it.
 *
 * <p><b>Back to back.</b> A move ends once its blocks are in place, and ZAS³ brings the air after
 * them over the next atmos ticks, so a box can be moved again before its air is there. Pinned then,
 * its rooms look empty: ZAS³ would form a second zone in each, which the arriving air replaces, and
 * the move would carry the second and leave the air behind (#129). So the hand-over waits for two
 * things, in turn:
 *
 * <ul>
 *   <li>until ZAS³ holds no part of the box for a move ({@link Relocations#isMoving}), before it
 *       pins. After {@link #WAIT_PERIODS} atmos ticks it gives up as {@code atmos_busy}, as when
 *       another mover never lets go;
 *   <li>until no zone in the box is paused. ZAS³ says a zone has arrived while it still looks at what
 *       the zone opens onto, as it must for a cabin with a hole in its hull. That can take another
 *       atmos tick or more, and until then the zone is paused and a begin is refused. ZAS³ doesn't say
 *       when it is done, but a begin asks exactly that and changes nothing if refused, so the
 *       hand-over begins again, up to {@link #WAIT_PERIODS} times. A zone paused for good, as by a
 *       paused dimension, then refuses the move as {@code atmos_paused}.
 * </ul>
 *
 * <p>Nothing has changed while it waits, and a move cancelled meanwhile pins and begins nothing.
 *
 * <p><b>Refusal codes.</b> A begin ZAS³ refuses refuses the move whole, with nothing changed. The
 * code is {@code atmos_} and the outcome's name in lower case, each one in {@link MoveRefusal} with a
 * message in {@code en_us.json}:
 *
 * <ul>
 *   <li>{@link MoveRefusal#ATMOS_PAUSED atmos_paused}: a zone in the box stays paused, because part
 *       of it, or of what it opens onto, is in an unloaded chunk, or the dimension's simulation is
 *       paused;
 *   <li>{@link MoveRefusal#ATMOS_BUSY atmos_busy}: a zone in the box is already being moved, by
 *       another mover, or part of the box stays held for one;
 *   <li>{@link MoveRefusal#ATMOS_TOO_LARGE atmos_too_large}: the zones in the box have more cells
 *       than ZAS³ allows in one move ({@code [atmos] relocation_max_cells}, 102,400 by default);
 *   <li>{@link MoveRefusal#ATMOS_UNLOADED atmos_unloaded}: a chunk the box or a zone in it spans
 *       isn't loaded;
 *   <li>{@link MoveRefusal#ATMOS_TIMED_OUT atmos_timed_out}, {@link MoveRefusal#ATMOS_ENDED
 *       atmos_ended}: the ticket was over before it began, as when the simulation was rebuilt in
 *       between.
 * </ul>
 *
 * <p>{@code BEGUN} lets the move go ahead, and so does {@code ABSENT}, which ZAS³'s API answers when
 * ZAS³ itself isn't running: there is no air to carry. An outcome a later ZAS³ adds gets a code by
 * the same rule. A begin that fails outright is the mover's {@link MoveRefusal#HANDOVER_FAILED}.
 *
 * <p>ZAS³ cancels a ticket that isn't completed within {@code [atmos] relocation_timeout_seconds}
 * (30 by default). A move longer than that loses its cabin air to the ordinary block changes, and is
 * logged.
 *
 * <p>Thread: server thread only.
 */
public final class ZasRelocationHandover implements RelocationHandover {
    /** Who moves the blocks, as ZAS³'s {@code ZoneRelocatedEvent} and {@code BlocksMovedEvent} name it. */
    public static final SourceId MOVER = SourceId.of(ExpeditionApi.MOD_ID, "ship_mover");

    /** The hand-over. It keeps nothing between moves: each move's pins come off when it is over. */
    public static final ZasRelocationHandover INSTANCE = new ZasRelocationHandover(null);

    /**
     * How many atmos ticks ({@link Atmospheres#periodTicks}) a move waits for ZAS³ to let go of its
     * box, and then how many times it begins while a zone in it is paused. Air on its way takes two or
     * three, and a zone that has arrived is paused for one or two more.
     */
    static final int WAIT_PERIODS = 5;

    /** The prefix of every refusal code this hand-over gives. */
    public static final String REFUSAL_PREFIX = "atmos_";

    /** Who keeps the cabin's pins after a move, or null for each move's own, taken off after. */
    private final @Nullable SourceId keeper;

    private ZasRelocationHandover(@Nullable SourceId keeper) {
        this.keeper = keeper;
    }

    /**
     * The hand-over that pins the box's enclosed air under {@code owner} and leaves it pinned, as a
     * ship does with its cabin.
     *
     * @param owner who holds the pins
     * @return the hand-over
     */
    public static ZasRelocationHandover keeping(SourceId owner) {
        return new ZasRelocationHandover(Objects.requireNonNull(owner, "owner"));
    }

    /**
     * Pins the enclosed air in {@code box}, then begins ZAS³'s relocation of the zones in it, once the
     * air of an earlier move has arrived there.
     *
     * @param from the level the blocks leave
     * @param box the blocks that will move
     * @return the ticket
     */
    @Override
    public ZasTicket begin(ServerLevel from, BoundingBox box) {
        SourceId owner = keeper != null ? keeper : SourceId.of(ExpeditionApi.MOD_ID, "move/" + UUID.randomUUID());
        return new ZasTicket(from, box, owner, keeper == null);
    }

    /**
     * The refusal code for the outcome of a begin.
     *
     * @param outcome what ZAS³'s begin answered
     * @return empty for {@code BEGUN} and {@code ABSENT}, which let the move go ahead; otherwise {@code
     *     atmos_} and the outcome's name in lower case
     */
    public static Optional<String> refusal(RelocationOutcome outcome) {
        return switch (outcome) {
            case BEGUN, ABSENT -> Optional.empty();
            case PAUSED -> Optional.of(MoveRefusal.ATMOS_PAUSED);
            case BUSY -> Optional.of(MoveRefusal.ATMOS_BUSY);
            case TOO_LARGE -> Optional.of(MoveRefusal.ATMOS_TOO_LARGE);
            case UNLOADED -> Optional.of(MoveRefusal.ATMOS_UNLOADED);
            case TIMED_OUT -> Optional.of(MoveRefusal.ATMOS_TIMED_OUT);
            case ENDED -> Optional.of(MoveRefusal.ATMOS_ENDED);
            // Never a begin's answer; and whatever a later ZAS³ adds.
            default -> Optional.of(REFUSAL_PREFIX + outcome.name().toLowerCase(Locale.ROOT));
        };
    }

    /** Whether ZAS³ holds any of a box for a move ({@link Relocations#isMoving}). */
    private static boolean held(ServerLevel level, BoundingBox box) {
        for (BlockPos pos :
                BlockPos.betweenClosed(box.minX(), box.minY(), box.minZ(), box.maxX(), box.maxY(), box.maxZ())) {
            if (Relocations.isMoving(level, pos)) {
                return true;
            }
        }
        return false;
    }

    /** One of ZAS³'s relocation tickets, seen as the mover's. */
    public static final class ZasTicket implements Ticket {
        private final ServerLevel from;
        private final BoundingBox box;
        private final SourceId owner;
        private final boolean unpin;
        private final CompletableFuture<Optional<String>> begun = new CompletableFuture<>();
        private final CompletableFuture<RelocationResult> ended = new CompletableFuture<>();
        private @Nullable RelocationTicket ticket;
        private @Nullable ServerLevel to;
        private boolean pinning;
        private boolean cancelled;
        private int waited;

        private ZasTicket(ServerLevel from, BoundingBox box, SourceId owner, boolean unpin) {
            this.from = from;
            this.box = box;
            this.owner = owner;
            this.unpin = unpin;
            tick();
        }

        /** Pins and begins once ZAS³ holds no part of the box, or gives up waiting for that. */
        @Override
        public void tick() {
            if (pinning || begun.isDone()) {
                return;
            }
            try {
                if (held(from, box)) {
                    if (waited++ >= WAIT_PERIODS * Atmospheres.periodTicks()) {
                        begun.complete(Optional.of(MoveRefusal.ATMOS_BUSY));
                    }
                    return;
                }
                pinning = true;
                CabinAir.pin(from, box, owner).thenCompose(pinned -> begin(1)).whenComplete((refusal, error) -> {
                    if (error != null) {
                        begun.completeExceptionally(error);
                    } else {
                        begun.complete(refusal);
                    }
                });
            } catch (RuntimeException e) {
                begun.completeExceptionally(e);
            }
        }

        /** Begins ZAS³'s relocation, and again at its next atmos tick while a zone in the box is paused. */
        private CompletableFuture<Optional<String>> begin(int attempt) {
            if (cancelled) {
                return CompletableFuture.completedFuture(Optional.of(MoveRefusal.ATMOS_ENDED));
            }
            RelocationTicket t = Relocations.begin(from, box, MOVER);
            ticket = t;
            return t.begun().thenCompose(result -> {
                if (result.outcome() == RelocationOutcome.PAUSED && attempt < WAIT_PERIODS) {
                    return begin(attempt + 1);
                }
                return CompletableFuture.completedFuture(refusal(result.outcome()));
            });
        }

        /**
         * ZAS³'s ticket, once the pins are on and the relocation has begun.
         *
         * @return the ticket, or null before then
         */
        public @Nullable RelocationTicket ticket() {
            return ticket;
        }

        /**
         * Who holds this move's pins.
         *
         * @return the owner
         */
        public SourceId owner() {
            return owner;
        }

        @Override
        public CompletableFuture<Optional<String>> begun() {
            return begun;
        }

        /**
         * How ZAS³ ended the move: once {@link #complete} or {@link #cancel} is called, it completes on
         * the server thread with what ZAS³'s step answered, {@code MOVED} once every zone has arrived,
         * or {@code CANCELLED} once they carry on where they were.
         *
         * @return the future, the same one every time
         */
        @Override
        public CompletableFuture<RelocationResult> ended() {
            return ended;
        }

        @Override
        public void complete(ServerLevel to, Vec3i offset) {
            this.to = to;
            RelocationTicket ticket = Objects.requireNonNull(this.ticket, "completed before it began");
            Relocations.complete(ticket, Destination.offset(to, offset)).whenComplete((result, error) -> {
                if (error == null && result.outcome() == RelocationOutcome.UNLOADED) {
                    // The mover holds both ends loaded, so this shouldn't happen. The blocks have
                    // moved: an open ticket would only hold the zones paused until it timed out.
                    ShipMover.LOGGER.warn(
                            "ZAS³ couldn't carry the air of {}: a chunk isn't loaded; it is released", ticket);
                    Relocations.cancel(ticket);
                } else if (error == null && result.outcome() != RelocationOutcome.MOVED) {
                    ShipMover.LOGGER.warn("ZAS³ didn't carry the air of {}: {}", ticket, result.outcome());
                } else if (error != null) {
                    ShipMover.LOGGER.warn("ZAS³ failed to carry the air of {}", ticket, error);
                }
                finish(result, error);
            });
        }

        @Override
        public void cancel() {
            cancelled = true;
            if (!pinning) {
                begun.complete(Optional.of(MoveRefusal.ATMOS_ENDED));
            }
            if (ticket == null) {
                finish(RelocationResult.of(RelocationOutcome.CANCELLED), null);
            } else {
                Relocations.cancel(ticket).whenComplete(this::finish);
            }
        }

        private void finish(RelocationResult result, @Nullable Throwable error) {
            if (unpin) {
                ZonePins.unpin(from, owner);
                if (to != null && to != from) {
                    ZonePins.unpin(to, owner);
                }
            }
            if (error != null) {
                ended.completeExceptionally(error);
            } else {
                ended.complete(result);
            }
        }

        @Override
        public String toString() {
            return "ZasTicket[" + (ticket == null ? owner : ticket) + "]";
        }
    }
}
