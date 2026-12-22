package dev.nacre;

import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class WorldAnchorTest {
    @Test void coordinatesStayPreciseAcrossTheWholeWorld() {
        var anchor = new WorldAnchor();
        for (double eye : new double[]{0.37, -5000.61, 102400.37, 1048576.37, -8_400_000.13, 29_999_983.7}) {
            anchor.follow(eye, -eye);
            assertEquals(eye - anchor.x(), anchor.localX(eye), 1.0 / 2048);
            assertEquals(-eye - anchor.z(), anchor.localZ(-eye), 1.0 / 2048);
            assertTrue(Math.abs(anchor.localX(eye)) < WorldAnchor.STEP);
        }
    }

    @Test void anchorHoldsWhileMovingNearby() {
        var anchor = new WorldAnchor();
        assertFalse(anchor.follow(WorldAnchor.STEP - 1, 1 - WorldAnchor.STEP));
        assertEquals(0, anchor.x());
        assertTrue(anchor.follow(WorldAnchor.STEP, 0));
        assertEquals(WorldAnchor.STEP, anchor.x());
        assertFalse(anchor.follow(1, 0));
        assertFalse(anchor.follow(2 * WorldAnchor.STEP - 1, 0));
    }

    @Test void periodicPatternsDoNotMoveWithTheAnchor() throws Exception {
        assertEquals(0, WorldAnchor.STEP % (64 * 16));
        try (var source = WorldAnchorTest.class.getResourceAsStream("/assets/nacre/terrain.metal")) {
            var period = Pattern.compile("constant float cloudPeriod = (\\d+)\\.f;")
                    .matcher(new String(source.readAllBytes(), StandardCharsets.UTF_8));
            assertTrue(period.find());
            assertEquals(0, WorldAnchor.STEP % Integer.parseInt(period.group(1)));
        }
    }
}
