package io.github.west3436.expedition.mover;

import io.github.west3436.expedition.ExpeditionMod;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.block.Block;

/** The tags the mover reads, which datapacks fill. */
public final class ExpeditionTags {
    /**
     * {@code expedition:immovable}: blocks a ship may not hold, because they break when moved. A move
     * of a box holding one is refused as {@link MoveRefusal#IMMOVABLE}. Expedition ships it empty;
     * pack makers add to it.
     */
    public static final TagKey<Block> IMMOVABLE =
            TagKey.create(Registries.BLOCK, ResourceLocation.fromNamespaceAndPath(ExpeditionMod.MOD_ID, "immovable"));

    /**
     * {@code expedition:crushable}: small natural plants, such as flowers, saplings and mushrooms,
     * that an arriving ship writes over, without drops, as it does the grass and snow a placed block
     * replaces (#130). Any other block that can't be replaced, such as a torch or a crop, refuses the
     * move as {@link MoveRefusal#BLOCKED}. Pack makers may change it.
     */
    public static final TagKey<Block> CRUSHABLE =
            TagKey.create(Registries.BLOCK, ResourceLocation.fromNamespaceAndPath(ExpeditionMod.MOD_ID, "crushable"));

    private ExpeditionTags() {}
}
