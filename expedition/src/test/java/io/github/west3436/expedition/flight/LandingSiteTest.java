package io.github.west3436.expedition.flight;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Set;
import org.junit.jupiter.api.Test;

/** Where a ship lands under a roof, from the layers that have ground in them, without the game. */
class LandingSiteTest {
    private static final int HEIGHT = 7;

    /** Rock at 0 to 30, a ledge at 50, and a bedrock roof at 123 to 127. */
    private static boolean nether(int y) {
        return y <= 30 || y == 50 || (y >= 123 && y <= 127);
    }

    @Test
    void lands_on_the_highest_ground_with_room_above_it() {
        assertEquals(50, LandingSite.floorBelow(128, 0, HEIGHT, LandingSiteTest::nether));
        assertEquals(30, LandingSite.floorBelow(50, 0, HEIGHT, LandingSiteTest::nether));
        assertEquals(-1, LandingSite.floorBelow(30, 0, HEIGHT, LandingSiteTest::nether));
    }

    @Test
    void room_is_as_many_clear_layers_as_the_ship_is_high() {
        assertEquals(12, LandingSite.floorBelow(20, 0, HEIGHT, Set.of(20, 12)::contains));
        assertEquals(-1, LandingSite.floorBelow(20, 0, HEIGHT, Set.of(20, 13)::contains));
    }

    @Test
    void the_roof_is_where_play_ends_in_a_level_that_goes_on_above() {
        assertEquals(128, LandingSite.roof(0, 128, true, LandingSiteTest::nether));
    }

    @Test
    void the_roof_is_the_highest_ground_in_a_level_that_ends_with_play() {
        // As in vanilla's cave worlds: the top of the roof has room for a ship, but isn't below it.
        int roof = LandingSite.roof(0, 256, false, LandingSiteTest::nether);
        assertEquals(127, roof);
        assertEquals(50, LandingSite.floorBelow(roof, 0, HEIGHT, LandingSiteTest::nether));
        assertEquals(-1, LandingSite.roof(0, 256, false, y -> false));
    }
}
