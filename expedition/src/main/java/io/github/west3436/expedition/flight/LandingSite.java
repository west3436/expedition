package io.github.west3436.expedition.flight;

import io.github.west3436.expedition.mover.MoveRefusal;
import io.github.west3436.expedition.mover.ShipMover;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.IntPredicate;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import org.jetbrains.annotations.Nullable;

/**
 * Where a ship lands (#29): on the highest solid ground under its footprint, the box's lowest layer
 * resting on it. Ground is anything that stops movement, as {@link Heightmap.Types#OCEAN_FLOOR}
 * reads it: not fluids, grass or snow layers, so a ship over a lake rests on its bed, with the water
 * written over. A footprint whose ground varies by more than the server allows is too uneven to land
 * on.
 *
 * <p>In a dimension whose type has a ceiling, such as the Nether, a ship lands below the roof (#131):
 * on the highest ground there with room for the whole box above it, and even enough to rest on.
 *
 * <p>This is only where the ground is: what stands on it, such as a torch, is {@link
 * io.github.west3436.expedition.mover.ShipMover#arrivalRefusal}'s to find.
 *
 * @param refusal why the ship can't land there, or empty if it can
 * @param origin where the box's lowest corner goes, if it can
 * @param lowest the lowest ground under the footprint, or a block below what is allowed if that is
 *     as far down as was looked
 * @param highest the highest ground under the footprint
 */
public record LandingSite(Optional<String> refusal, BlockPos origin, int lowest, int highest) {
    /**
     * Whether the ship may land.
     *
     * @return true if nothing refuses it
     */
    public boolean ok() {
        return refusal.isEmpty();
    }

    /**
     * Finds where a box lands, centred on a column. The chunks under the footprint are loaded, and
     * generated if they never were, unless it reaches outside the world border, where nothing lands.
     *
     * @param level the level it lands in
     * @param size the box, for its size; where it is now doesn't matter
     * @param x the column's X, where the middle of the box goes
     * @param z the column's Z
     * @param maxUneven the most the ground may vary under the footprint, in blocks
     * @param ship the ship's own box if it is in this level, whose blocks aren't ground; or null
     * @return the site
     */
    public static LandingSite find(
            ServerLevel level, BoundingBox size, int x, int z, int maxUneven, @Nullable BoundingBox ship) {
        int minX = x - size.getXSpan() / 2;
        int minZ = z - size.getZSpan() / 2;
        // The middle first: a column at the far end of an int has no footprint around it.
        if (!level.getWorldBorder().isWithinBounds((double) x, (double) z)
                || !ShipMover.insideBorder(level, size.moved(minX - size.minX(), 0, minZ - size.minZ()))) {
            int none = level.getMinBuildHeight() - 1;
            return new LandingSite(
                    Optional.of(MoveRefusal.OUTSIDE_BORDER), new BlockPos(minX, none + 1, minZ), none, none);
        }
        if (level.dimensionType().hasCeiling()) {
            return underRoof(new Footprint(level, minX, minZ, size, ship), size.getYSpan(), maxUneven);
        }
        int[] tops = new int[size.getXSpan() * size.getZSpan()];
        BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
        int i = 0;
        for (int dx = 0; dx < size.getXSpan(); dx++) {
            for (int dz = 0; dz < size.getZSpan(); dz++) {
                tops[i++] = top(level, minX + dx, minZ + dz, ship, at);
            }
        }
        return judge(
                tops, minX, minZ, level.getMinBuildHeight(), level.getMaxBuildHeight(), size.getYSpan(), maxUneven);
    }

    /** The highest ground in a column, or one below the level's floor if there is none. */
    private static int top(ServerLevel level, int x, int z, @Nullable BoundingBox ship, BlockPos.MutableBlockPos at) {
        ChunkAccess chunk = level.getChunk(x >> 4, z >> 4);
        int y = chunk.getHeight(Heightmap.Types.OCEAN_FLOOR, x & 15, z & 15);
        if (ship == null || x < ship.minX() || x > ship.maxX() || z < ship.minZ() || z > ship.maxZ()) {
            return y;
        }
        // The ship leaves before it lands, so its own blocks aren't ground.
        for (; y >= level.getMinBuildHeight(); y--) {
            if (ship.isInside(x, y, z)) {
                continue;
            }
            BlockState state = chunk.getBlockState(at.set(x, y, z));
            if (state.blocksMotion() && !state.liquid()) {
                return y;
            }
        }
        return y;
    }

    /** Where a box lands below a level's roof: on the highest ground that has room for it and is even. */
    private static LandingSite underRoof(Footprint under, int height, int maxUneven) {
        int minY = under.level.getMinBuildHeight();
        int maxY = minY + under.level.dimensionType().logicalHeight();
        LandingSite uneven = null;
        int above = roof(minY, maxY, maxY < under.level.getMaxBuildHeight(), under::hasGround);
        while ((above = floorBelow(above, minY, height, under::hasGround)) >= minY) {
            LandingSite site =
                    judge(under.tops(above, maxUneven), under.minX, under.minZ, minY, maxY, height, maxUneven);
            if (site.ok()) {
                return site;
            }
            uneven = uneven == null ? site : uneven;
        }
        return uneven != null
                ? uneven
                : new LandingSite(
                        Optional.of(FlightRefusal.NO_GROUND),
                        new BlockPos(under.minX, minY, under.minZ),
                        minY - 1,
                        minY - 1);
    }

    /**
     * The layer a level's roof is at, which a ship has to stay below. A level that is higher than it
     * is played in, as the Nether is, has its roof where play ends ({@code logical_height}). In any
     * other it is the highest ground, whatever that is.
     *
     * @param minY the level's lowest block
     * @param maxY one above the highest block play reaches
     * @param marked whether the level goes on above {@code maxY}
     * @param ground whether a layer has any ground under the footprint
     * @return the layer, or one below {@code minY} if there is no ground at all
     */
    static int roof(int minY, int maxY, boolean marked, IntPredicate ground) {
        return marked ? maxY : floorBelow(maxY, minY, 0, ground);
    }

    /**
     * The next ground down with room above it, for the whole footprint.
     *
     * @param above a layer to stay below, which has ground in it or is the roof's
     * @param minY the level's lowest block
     * @param height how many layers with no ground at all have to be above it
     * @param ground whether a layer has any ground under the footprint
     * @return the ground's layer, or one below {@code minY} if there is none
     */
    static int floorBelow(int above, int minY, int height, IntPredicate ground) {
        int ceiling = above;
        for (int y = above - 1; y >= minY; y--) {
            if (ground.test(y)) {
                if (ceiling - y > height) {
                    return y;
                }
                ceiling = y;
            }
        }
        return minY - 1;
    }

    /**
     * The columns under a box, read a layer at a time. A section with no ground in it is passed over
     * by its palette, and a layer is read only up to its first ground, so solid rock and open air
     * both cost little.
     */
    private static final class Footprint {
        private static final Predicate<BlockState> GROUND = Heightmap.Types.OCEAN_FLOOR.isOpaque();

        private final ServerLevel level;
        private final int minX;
        private final int minZ;
        private final int maxX;
        private final int maxZ;

        /** The ship's own box, if it is in this level: it leaves before it lands, so it isn't ground. */
        @Nullable
        private final BoundingBox ship;

        private final List<ChunkAccess> chunks = new ArrayList<>();

        Footprint(ServerLevel level, int minX, int minZ, BoundingBox size, @Nullable BoundingBox ship) {
            this.level = level;
            this.minX = minX;
            this.minZ = minZ;
            this.maxX = minX + size.getXSpan() - 1;
            this.maxZ = minZ + size.getZSpan() - 1;
            this.ship = ship;
            for (int cx = minX >> 4; cx <= maxX >> 4; cx++) {
                for (int cz = minZ >> 4; cz <= maxZ >> 4; cz++) {
                    chunks.add(level.getChunk(cx, cz));
                }
            }
        }

        /** Whether any column has ground at a height. */
        boolean hasGround(int y) {
            for (ChunkAccess chunk : chunks) {
                LevelChunkSection section = chunk.getSection(chunk.getSectionIndex(y));
                if (section.hasOnlyAir() || !section.maybeHas(GROUND)) {
                    continue;
                }
                ChunkPos pos = chunk.getPos();
                for (int z = Math.max(minZ, pos.getMinBlockZ()); z <= Math.min(maxZ, pos.getMaxBlockZ()); z++) {
                    for (int x = Math.max(minX, pos.getMinBlockX()); x <= Math.min(maxX, pos.getMaxBlockX()); x++) {
                        if (isGround(section, x, y, z)) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }

        /**
         * The highest ground in each column at a floor or below it, looked for no further down than
         * the floor may vary; a column with none that near is given one block deeper than that.
         */
        int[] tops(int floor, int maxUneven) {
            int lowest = Math.max(level.getMinBuildHeight(), floor - maxUneven);
            int[] tops = new int[(maxX - minX + 1) * (maxZ - minZ + 1)];
            int i = 0;
            for (ChunkAccess chunk : chunks) {
                ChunkPos pos = chunk.getPos();
                for (int z = Math.max(minZ, pos.getMinBlockZ()); z <= Math.min(maxZ, pos.getMaxBlockZ()); z++) {
                    for (int x = Math.max(minX, pos.getMinBlockX()); x <= Math.min(maxX, pos.getMaxBlockX()); x++) {
                        int y = floor;
                        while (y >= lowest && !isGround(chunk.getSection(chunk.getSectionIndex(y)), x, y, z)) {
                            y--;
                        }
                        tops[i++] = y >= lowest ? y : floor - maxUneven - 1;
                    }
                }
            }
            return tops;
        }

        private boolean isGround(LevelChunkSection section, int x, int y, int z) {
            return GROUND.test(section.getBlockState(x & 15, y & 15, z & 15))
                    && (ship == null || !ship.isInside(x, y, z));
        }
    }

    /**
     * Judges the ground under a footprint, without the world.
     *
     * @param tops the highest ground in each column, one below {@code minY} where there is none
     * @param minX the footprint's lowest X
     * @param minZ the footprint's lowest Z
     * @param minY the level's lowest block
     * @param maxY the level's build limit, one above its highest block
     * @param height the box's height
     * @param maxUneven the most the ground may vary, in blocks
     * @return the site
     */
    static LandingSite judge(int[] tops, int minX, int minZ, int minY, int maxY, int height, int maxUneven) {
        int lowest = Integer.MAX_VALUE;
        int highest = Integer.MIN_VALUE;
        for (int top : tops) {
            lowest = Math.min(lowest, top);
            highest = Math.max(highest, top);
        }
        BlockPos origin = new BlockPos(minX, highest + 1, minZ);
        if (highest < minY || highest + height >= maxY) {
            return new LandingSite(Optional.of(FlightRefusal.NO_GROUND), origin, lowest, highest);
        }
        if (highest - lowest > maxUneven) {
            return new LandingSite(Optional.of(FlightRefusal.TOO_UNEVEN), origin, lowest, highest);
        }
        return new LandingSite(Optional.empty(), origin, lowest, highest);
    }
}
