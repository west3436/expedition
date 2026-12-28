package io.github.west3436.expedition.mover;

import io.github.west3436.expedition.ship.BlockWeights;
import io.github.west3436.ss13.tick.TickBudget;
import io.github.west3436.zas.api.mutation.BlockGeometry;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.decoration.BlockAttachedEntity;
import net.minecraft.world.entity.decoration.HangingEntity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.portal.DimensionTransition;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

/**
 * One move in progress, from {@link ShipMover#start} until its {@link #result()} completes. It runs in
 * phases, each of which may span several server ticks:
 *
 * <ol>
 *   <li><b>Waiting:</b> the hand-over has begun, and the job waits for it to be ready. Then it asks
 *       its checks again; a refusal cancels the hand-over, and nothing has changed.
 *   <li><b>Carrying:</b> position by position, in {@link BoxWalk} order, each block, its block
 *       entity's saved state and its scheduled ticks go from the source to the destination in one
 *       step, with {@link QuietBlocks}. At every tick boundary each block is at exactly one end, so
 *       nothing is lost or made twice whatever the world does between ticks. The walk goes from the
 *       top down, and each entity goes when the walk reaches the layer that holds it up, before
 *       the rest of that layer and with the blocks about its feet, so that it never loses its floor
 *       at one end nor arrives before it at the other (#128, {@link #carryAboard}). When the last
 *       position is carried, in the same tick, whatever nothing in the box holds up follows, and
 *       the hand-over completes. That last tick starts fresh and carries only a short slice, a
 *       {@link #LAST_TICK_SHARE share} of the budget, so the hand-over fits in what is left. A move
 *       whose boxes overlap is carried in one tick, with every entity after the blocks.
 *   <li><b>Settling:</b> position by position over the faces of both boxes, the neighbours hear of
 *       the change ({@link QuietBlocks#settle}).
 * </ol>
 *
 * <p>Both ends' chunks, and the chunks a block beyond them, are held loaded for the whole move.
 */
public final class MoveJob {
    /**
     * The last tick of carrying spends no more than this share of a tick's budget (a quarter) on its
     * slice of positions, leaving the rest for the entities and the hand-over's completion, which
     * follow in the same tick (#70).
     */
    private static final int LAST_TICK_SHARE = 4;

    /**
     * How far beyond an entity's own footprint the blocks that go with it reach. The rest of its
     * deck may follow a tick or more later, and a sprinting player covers about 0.3 blocks a tick.
     */
    private static final int FOOTING = 2;

    /** How far above its floor an entity still counts as standing on it. */
    private static final double TOUCHING = 0.1;

    /** How far above the layer being carried an entity that arrived may be and still get footing: a jump. */
    private static final double IN_REACH = 3;

    /** Holds a move's chunks loaded; its value is the job's number, so two moves never share one. */
    private static final TicketType<Long> MOVING = TicketType.create("expedition_move", Long::compare);

    private enum Phase {
        WAITING,
        CARRYING,
        SETTLING,
        DONE
    }

    private final long id;
    private final MoveRequest request;
    private final MoveSettings settings;
    private final Vec3i offset;
    private final BoundingBox destination;
    private final CompletableFuture<MoveResult> result = new CompletableFuture<>();
    private RelocationHandover.Ticket ticket;
    private final List<ChunkPos> heldFrom = new ArrayList<>();
    private final List<ChunkPos> heldTo = new ArrayList<>();
    private final BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
    private final BlockPos.MutableBlockPos there = new BlockPos.MutableBlockPos();
    /** The light checks of this tick's block changes, handed to the light engines as the tick's work ends. */
    private final LightChecks lights = new LightChecks();

    private Phase phase = Phase.WAITING;
    private boolean ticketOpen;
    private BoxWalk carry;
    /** Positions carried ahead of the walk with an entity they hold up, which the walk passes over. */
    private final Set<BlockPos> carriedFirst = new HashSet<>();

    /** The entities still aboard at the source, by the layer they go with, as this tick's work found them. */
    private final TreeMap<Integer, List<Entity>> aboard = new TreeMap<>();

    /** The entities carried so far, with their passengers. */
    private final Set<UUID> carriedEntities = new HashSet<>();

    private BoxWalk shell;
    private LevelChunk fromChunk;
    private LevelChunk toChunk;
    private double mass;
    private int blocks;
    private int blockEntities;
    private int entities;
    private int entitiesLeft;
    private TickBudget budget;
    private int budgetTick = Integer.MIN_VALUE;
    private int firstTick = -1;
    private int lastTick;
    private long nanos;
    private boolean working;
    /** How the move ended, once it has: a refusal code, or empty if it moved. */
    private Optional<String> ended;

    MoveJob(long id, MoveRequest request, MoveSettings settings) {
        this.id = id;
        this.request = request;
        this.settings = settings;
        this.offset = request.offset();
        this.destination = request.destination();
    }

    /** Holds both ends' chunks loaded and begins the hand-over: nothing has changed yet. */
    void begin() {
        hold(request.from(), request.box(), heldFrom);
        hold(request.to(), destination, heldTo);
        ticket = settings.handover().begin(request.from(), request.box());
        ticketOpen = true;
    }

    /**
     * How the move runs.
     *
     * @return the settings it was started with
     */
    public MoveSettings settings() {
        return settings;
    }

    /**
     * What is being moved.
     *
     * @return the request
     */
    public MoveRequest request() {
        return request;
    }

    /**
     * How the move ends: it completes on the server thread once the neighbours at both ends have
     * been updated, or once the move is refused. It completes exceptionally only if the move failed
     * part-way through, which is a bug.
     *
     * @return the future, the same one every time
     */
    public CompletableFuture<MoveResult> result() {
        return result;
    }

    /**
     * Whether the move is over.
     *
     * @return true once {@link #result()} has completed
     */
    public boolean isDone() {
        return phase == Phase.DONE;
    }

    /**
     * Whether the job holds a position: it is in the box or the destination box, in their levels.
     *
     * @param level the level
     * @param pos the position
     * @return true while the move isn't over
     */
    boolean holds(ServerLevel level, BlockPos pos) {
        return !isDone()
                && ((level == request.from() && request.box().isInside(pos))
                        || (level == request.to() && destination.isInside(pos)));
    }

    /**
     * Whether either of the job's boxes overlaps a box.
     *
     * @param level the box's level
     * @param box the box
     * @return true while the move isn't over
     */
    boolean overlaps(ServerLevel level, BoundingBox box) {
        return !isDone()
                && ((level == request.from() && request.box().intersects(box))
                        || (level == request.to() && destination.intersects(box)));
    }

    /**
     * Whether a position is where the move is still setting the ship down, before its hand-over has
     * been told that it arrived.
     *
     * @param level the level
     * @param pos the position
     * @return true if it is in the destination box while the blocks are being carried
     */
    boolean arriving(ServerLevel level, BlockPos pos) {
        return phase == Phase.CARRYING && level == request.to() && destination.isInside(pos);
    }

    /** Whether the job is waiting for its hand-over, and so needs no share of the tick's budget. */
    boolean waiting() {
        return phase == Phase.WAITING && ticket != null && !ticket.begun().isDone();
    }

    /** Gives a hand-over that hasn't begun its turn: once a server tick. */
    void tickHandover() {
        if (waiting()) {
            ticket.tick();
        }
    }

    /**
     * The move's own budget for a tick, within the server's: new when the tick is, so that being
     * worked twice in one tick doesn't double it.
     *
     * @param tick the server's tick count
     * @param shared the server's budget for that tick
     * @return the budget
     */
    TickBudget budget(int tick, TickBudget shared) {
        if (budget == null || budgetTick != tick) {
            budgetTick = tick;
            budget = new TickBudget(settings.workPerTick(), settings.nanosPerTick(), shared);
        }
        return budget;
    }

    /**
     * Does as much of the move as the budget allows.
     *
     * @param budget this tick's budget, shared with the other moves
     * @param tick the server's tick count
     */
    void work(TickBudget budget, int tick) {
        if (firstTick < 0) {
            firstTick = tick;
        }
        lastTick = tick;
        long start = System.nanoTime();
        working = true;
        try {
            if (phase == Phase.WAITING) {
                await();
            }
            if (phase == Phase.CARRYING) {
                carry(budget, start);
            }
            if (phase == Phase.SETTLING) {
                settle(budget, start);
            }
        } finally {
            working = false;
            lights.flush();
            long spent = System.nanoTime() - start;
            nanos += spent;
            budget.spendNanos(spent);
            // The result is completed once this tick's time is counted in it.
            if (ended != null && !result.isDone()) {
                result.complete(resultOf(ended));
            }
        }
    }

    /** Ends the move with an error, after something threw part-way through. */
    void fail(Throwable error) {
        closeTicket();
        finish();
        result.completeExceptionally(error);
    }

    /** Refuses the move before anything changed. */
    void refuse(String code) {
        closeTicket();
        finish();
        end(Optional.of(code));
    }

    /** Ends the move: the result completes now, or, inside {@link #work}, once its time is counted. */
    private void end(Optional<String> refusal) {
        ended = refusal;
        if (!working) {
            result.complete(resultOf(refusal));
        }
    }

    private MoveResult resultOf(Optional<String> refusal) {
        return refusal.isPresent()
                ? MoveResult.refused(refusal.get(), ticks(), nanos)
                : new MoveResult(Optional.empty(), mass, blocks, blockEntities, entities, entitiesLeft, ticks(), nanos);
    }

    private void await() {
        if (!ticket.begun().isDone()) {
            return;
        }
        Optional<String> refusal;
        try {
            refusal = ticket.begun().join();
        } catch (CompletionException | CancellationException e) {
            ShipMover.LOGGER.warn("The relocation hand-over for {} failed; the move is refused", request, e);
            refusal = Optional.of(MoveRefusal.HANDOVER_FAILED);
        }
        if (refusal.isEmpty()) {
            refusal = ShipMover.firstRefusal(request, settings, this);
        }
        if (refusal.isPresent()) {
            refuse(refusal.get());
            return;
        }
        for (MoveCheck check : settings.checks()) {
            check.cleared(request);
        }
        // The box's own order unless the boxes overlap, in which case each destination must be
        // emptied before it is written, and the whole carry is done in this one tick. The server's
        // ceiling for a short hop (ShipCeiling.hopExceeds) keeps that tick bounded.
        carry = request.overlaps() ? BoxWalk.ahead(request.box(), offset) : BoxWalk.topDown(request.box());
        phase = Phase.CARRYING;
    }

    private void carry(TickBudget budget, long start) {
        if (request.overlaps()) {
            // Done in one tick, before any entity can look: they all follow the last block.
            while (carry.hasNext()) {
                step(budget);
            }
        } else {
            findAboard();
            carrySlice(budget, start);
        }
        if (carry.hasNext()) {
            return;
        }
        moveRest(budget);
        ticketOpen = false;
        ticket.complete(request.to(), offset);
        shell = BoxWalk.shell(request.box());
        phase = Phase.SETTLING;
    }

    /** Carries as many positions as this tick may, each layer's entities ahead of the layer. */
    private void carrySlice(TickBudget budget, long start) {
        int layer = Integer.MAX_VALUE; // above every layer, so that this tick's first is looked at
        if (carry.remaining() <= lastSlice()) {
            // The last tick: the slice may spend a share of the budget, and the rest is left for the
            // entities and the hand-over's completion, which go in this tick too and can't be cut
            // short. If the slice doesn't fit, the next tick carries on with it.
            TickBudget slice = new TickBudget(
                    Math.max(1, settings.workPerTick() / LAST_TICK_SHARE),
                    Math.max(1, settings.nanosPerTick() / LAST_TICK_SHARE),
                    budget);
            while (carry.hasNext() && !slice.spent(start)) {
                if (carry.layer() != layer) {
                    layer = carry.layer();
                    carryAboard(budget, layer);
                }
                step(slice);
            }
        } else {
            while (carry.hasNext() && !budget.spent(start)) {
                if (carry.remaining() <= lastSlice()) {
                    return; // the last slice starts a tick of its own
                }
                if (carry.layer() != layer) {
                    layer = carry.layer();
                    carryAboard(budget, layer);
                }
                step(budget);
            }
        }
    }

    /** Carries the walk's next position, unless it went first with an entity it holds up. */
    private void step(TickBudget budget) {
        BlockPos pos = carry.next(at);
        if (carriedFirst.isEmpty() || !carriedFirst.remove(pos)) {
            carryOne(budget, pos);
        } else {
            budget.spend(MoveSettings.POSITION);
        }
    }

    /**
     * How many positions the last tick of carrying may hold: as many as a {@link #LAST_TICK_SHARE
     * share} of the work budget carries, if every one is a block. The positions before them are
     * carried in the ticks before.
     */
    private long lastSlice() {
        return Math.max(1, settings.workPerTick() / LAST_TICK_SHARE / (MoveSettings.POSITION + MoveSettings.BLOCK));
    }

    private void carryOne(TickBudget budget, BlockPos pos) {
        budget.spend(MoveSettings.POSITION);
        there.setWithOffset(pos, offset);
        ServerLevel from = request.from();
        ServerLevel to = request.to();
        LevelChunk source = fromChunk = chunk(from, pos, fromChunk);
        BlockState state = source.getBlockState(pos);
        LevelChunk target = toChunk = chunk(to, there, toChunk);
        BlockState replaced = target.getBlockState(there);
        if (state.isAir() && replaced.isAir()) {
            return;
        }
        budget.spend(MoveSettings.BLOCK);
        CompoundTag saved = state.hasBlockEntity() ? QuietBlocks.takeBlockEntity(from, source, pos) : null;
        QuietBlocks.moveTicks(from, pos, state, to, offset);
        QuietBlocks.set(from, source, pos, Blocks.AIR.defaultBlockState(), lights);
        if (replaced.hasBlockEntity()) {
            // Only a replaceable block, such as a snow layer, was here when the move began: the checks
            // refused anything else. It is written over, without drops.
            target.removeBlockEntity(there);
        }
        QuietBlocks.set(to, target, there, state, lights);
        // ZAS³ sees block changes through LevelChunk.setBlockState, which the quiet writes go
        // around: tell it of both ends, or it keeps the hull where it took off and never sees it
        // land.
        BlockGeometry.markDirty(from, pos);
        BlockGeometry.markDirty(to, there.immutable());
        if (QuietBlocks.putBlockEntity(to, target, there, state, saved) != null) {
            budget.spend(MoveSettings.BLOCK_ENTITY);
            blockEntities++;
        }
        if (!state.isAir()) {
            blocks++;
            mass += BlockWeights.weight(state);
        }
    }

    /**
     * Finds the entities still aboard at the source, and the layer each goes with. They are looked
     * for afresh in each tick's work, since they walk about between ticks.
     */
    private void findAboard() {
        aboard.clear();
        for (Entity entity : inBox()) {
            int layer = entity instanceof BlockAttachedEntity ? hangsFrom(entity) : standsOn(entity);
            aboard.computeIfAbsent(layer, y -> new ArrayList<>()).add(entity);
        }
    }

    /** Every entity whose feet are in the box, without passengers and those already carried. */
    private List<Entity> inBox() {
        BoundingBox box = request.box();
        return List.copyOf(request.from()
                .getEntities(
                        (Entity) null,
                        AABB.of(box),
                        e -> e.getRootVehicle() == e
                                && !e.isRemoved()
                                && box.isInside(e.blockPosition())
                                && !carriedEntities.contains(e.getUUID())));
    }

    /**
     * Carries the entities that go with a layer, as the walk reaches it and before the rest of it:
     * each with the blocks about its feet, in this tick, whatever the budget says. So at every tick
     * boundary an entity is at the same end as its floor, however many ticks the layer takes.
     *
     * <p>A layer that takes several ticks is looked at again in each. Whoever arrived in an earlier
     * one may have walked on since, so the blocks about where they are now go first too.
     */
    private void carryAboard(TickBudget budget, int layer) {
        ServerLevel to = request.to();
        for (UUID id : carriedEntities) {
            Entity arrived = to.getEntity(id);
            if (arrived != null) {
                AABB was = arrived.getBoundingBox().move(-offset.getX(), -offset.getY(), -offset.getZ());
                if (was.minY >= layer && was.minY < layer + IN_REACH) {
                    carryFooting(budget, was, layer);
                }
            }
        }
        while (!aboard.isEmpty() && aboard.lastKey() >= layer) {
            for (Entity entity : aboard.pollLastEntry().getValue()) {
                if (entity.isRemoved()) {
                    continue;
                }
                if (entity instanceof BlockAttachedEntity) {
                    carryHeld(budget, entity);
                } else {
                    carryFooting(budget, entity.getBoundingBox(), layer);
                }
                moveEntity(budget, entity);
            }
        }
    }

    /** Carries the blocks of a layer beneath a body and {@link #FOOTING} blocks around it. */
    private void carryFooting(TickBudget budget, AABB body, int layer) {
        BoundingBox box = request.box();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int maxX = Math.min(box.maxX(), Mth.floor(body.maxX) + FOOTING);
        int maxZ = Math.min(box.maxZ(), Mth.floor(body.maxZ) + FOOTING);
        for (int z = Math.max(box.minZ(), Mth.floor(body.minZ) - FOOTING); z <= maxZ; z++) {
            for (int x = Math.max(box.minX(), Mth.floor(body.minX) - FOOTING); x <= maxX; x++) {
                carryAhead(budget, pos.set(x, layer, z));
            }
        }
    }

    /**
     * Carries the positions of the box that an item frame, a painting or a leash knot hangs on, and
     * those it fills. Left without them, its next look at them, every 101 ticks, would pop it off,
     * dropping it and what it holds.
     */
    private void carryHeld(TickBudget budget, Entity entity) {
        for (AABB part : List.of(entity.getBoundingBox().deflate(1.0E-7), holdOf(entity))) {
            for (BlockPos pos : cells(part)) {
                if (request.box().isInside(pos)) {
                    carryAhead(budget, pos);
                }
            }
        }
    }

    /** Carries one position of the box ahead of the walk, unless it has gone already. */
    private void carryAhead(TickBudget budget, BlockPos pos) {
        if (!carry.given(pos) && carriedFirst.add(pos.immutable())) {
            carryOne(budget, pos);
        }
    }

    /** Where the blocks an entity hangs on are: half a block behind it, or a leash knot's own fence. */
    private static AABB holdOf(Entity entity) {
        AABB fills = entity.getBoundingBox();
        AABB holds = entity instanceof HangingEntity hanging
                ? fills.move(Vec3.atLowerCornerOf(
                                hanging.getDirection().getOpposite().getNormal())
                        .scale(0.5))
                : fills;
        return holds.deflate(1.0E-7);
    }

    private static Iterable<BlockPos> cells(AABB part) {
        return BlockPos.betweenClosed(
                BlockPos.containing(part.minX, part.minY, part.minZ),
                BlockPos.containing(part.maxX, part.maxY, part.maxZ));
    }

    /**
     * The layer a hanging entity goes with: the highest one that holds it, which the walk takes
     * first. Not before then, since what it hangs on may be the floor somebody stands on.
     */
    private int hangsFrom(Entity entity) {
        return Math.min(request.box().maxY(), Mth.floor(holdOf(entity).maxY));
    }

    /**
     * The layer an entity goes with: the one that holds it up. That is the highest surface beneath
     * it, whether it stands there or is in the air above it, or the layer it is in if that is water
     * it floats in or a ladder it hangs on. An entity with nothing beneath it in the box goes after
     * the last block.
     *
     * @return the layer, or one below the box if nothing in the box holds it up
     */
    private int standsOn(Entity entity) {
        ServerLevel from = request.from();
        BoundingBox box = request.box();
        AABB body = entity.getBoundingBox().deflate(1.0E-7, 0, 1.0E-7);
        double feet = body.minY + TOUCHING;
        CollisionContext context = CollisionContext.of(entity);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int layer = box.minY() - 1;
        double top = Double.NEGATIVE_INFINITY;
        for (int y = Math.min(box.maxY(), Mth.floor(feet)); y >= box.minY(); y--) {
            for (int x = Mth.floor(body.minX); x <= Mth.floor(body.maxX); x++) {
                for (int z = Mth.floor(body.minZ); z <= Mth.floor(body.maxZ); z++) {
                    pos.set(x, y, z);
                    BlockState state = box.isInside(pos) ? from.getBlockState(pos) : null;
                    if (state == null || state.isAir()) {
                        continue;
                    }
                    for (AABB part : state.getCollisionShape(from, pos, context).toAabbs()) {
                        double surface = y + part.maxY;
                        if (surface <= feet
                                && surface > top
                                && x + part.minX < body.maxX
                                && x + part.maxX > body.minX
                                && z + part.minZ < body.maxZ
                                && z + part.maxZ > body.minZ) {
                            top = surface;
                            layer = y;
                        }
                    }
                }
            }
            // A fence reaches half a block into the layer above its own, so one more layer may beat this.
            if (y < layer) {
                break;
            }
        }
        if (feet - top > 2 * TOUCHING && hangsOrFloats(entity)) {
            return Math.min(box.maxY(), entity.blockPosition().getY());
        }
        return layer;
    }

    /** Whether the block an entity's feet are in keeps it up though it has no surface. */
    private static boolean hangsOrFloats(Entity entity) {
        return !entity.level().getFluidState(entity.blockPosition()).isEmpty()
                || (entity instanceof LivingEntity living && living.onClimbable());
    }

    /**
     * Carries every entity left in the box, once the blocks are all in place and in the same tick:
     * those nothing in the box holds up, and in a move done in one tick all of them.
     */
    private void moveRest(TickBudget budget) {
        for (Entity entity : inBox()) {
            moveEntity(budget, entity);
        }
    }

    /** Carries one entity, with its passengers, by the move's offset. */
    private void moveEntity(TickBudget budget, Entity entity) {
        ServerLevel to = request.to();
        budget.spend(MoveSettings.ENTITY);
        entity.getSelfAndPassengers().forEach(e -> carriedEntities.add(e.getUUID()));
        Vec3 pos = entity.position().add(offset.getX(), offset.getY(), offset.getZ());
        boolean arrived;
        if (request.sameLevel()) {
            arrived = entity.teleportTo(to, pos.x, pos.y, pos.z, Set.of(), entity.getYRot(), entity.getXRot());
        } else {
            arrived = entity.changeDimension(new DimensionTransition(
                            to,
                            pos,
                            entity.getDeltaMovement(),
                            entity.getYRot(),
                            entity.getXRot(),
                            DimensionTransition.DO_NOTHING))
                    != null;
        }
        if (arrived) {
            entities++;
        } else {
            entitiesLeft++;
            ShipMover.LOGGER.warn("{} didn't go with the move of {}: its teleport was refused", entity, request);
        }
    }

    private void settle(TickBudget budget, long start) {
        while (shell.hasNext() && !budget.spent(start)) {
            budget.spend(MoveSettings.SETTLE);
            BlockPos pos = shell.next(at);
            there.setWithOffset(pos, offset);
            // Only the sides out of the box: inside, nothing changed relative to the block.
            int sides = QuietBlocks.sidesOut(request.box(), pos.getX(), pos.getY(), pos.getZ());
            QuietBlocks.settle(request.from(), pos, sides);
            QuietBlocks.settle(request.to(), there, sides);
        }
        if (shell.hasNext()) {
            return;
        }
        finish();
        end(Optional.empty());
    }

    /** Cancels the hand-over unless it has already been completed or cancelled. */
    private void closeTicket() {
        if (ticketOpen) {
            ticketOpen = false;
            ticket.cancel();
        }
    }

    private int ticks() {
        return firstTick < 0 ? 0 : lastTick - firstTick + 1;
    }

    private void finish() {
        phase = Phase.DONE;
        // The hand-over carries on for a few ticks after the blocks: keep both ends loaded for it.
        if (ticket == null || ticketOpen || ticket.ended().isDone()) {
            releaseAll();
        } else {
            ticket.ended().whenComplete((r, e) -> releaseAll());
        }
    }

    private void releaseAll() {
        release(request.from(), heldFrom);
        release(request.to(), heldTo);
    }

    /** The loaded chunk that holds a position, reusing the last one when it is the same. */
    private static LevelChunk chunk(ServerLevel level, BlockPos pos, LevelChunk last) {
        int x = pos.getX() >> 4;
        int z = pos.getZ() >> 4;
        if (last != null && last.getPos().x == x && last.getPos().z == z) {
            return last;
        }
        LevelChunk chunk = level.getChunkSource().getChunkNow(x, z);
        if (chunk == null) {
            throw new IllegalStateException("chunk " + x + ", " + z + " of "
                    + level.dimension().location() + " unloaded during a move, though the move held it");
        }
        return chunk;
    }

    /** Holds the chunks of a box, and of a block beyond it, loaded: neighbour updates reach that far. */
    private void hold(ServerLevel level, BoundingBox box, List<ChunkPos> held) {
        for (ChunkPos pos : ShipMover.chunks(box)) {
            level.getChunkSource().addRegionTicket(MOVING, pos, 0, id);
            held.add(pos);
        }
    }

    private void release(ServerLevel level, List<ChunkPos> held) {
        for (ChunkPos pos : held) {
            level.getChunkSource().removeRegionTicket(MOVING, pos, 0, id);
        }
        held.clear();
    }

    @Override
    public String toString() {
        return "MoveJob[" + id + ", " + phase + ", " + request + "]";
    }
}
