package com.gathin.tvhome;

import org.junit.Test;

import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class NightPlanTest {
    private static final ZoneId DELHI = ZoneId.of("Asia/Kolkata");

    private static long at(int day, int hour, int minute) {
        return LocalDateTime.of(2026, 12, day, hour, minute).atZone(DELHI).toInstant().toEpochMilli();
    }

    private static NightPlan plan(String schedule, int from, int to, long manual) {
        return new NightPlan(schedule, from, to, 600, manual, 28.65, 77.23);
    }

    @Test
    public void fromToAcrossMidnightAndWithinADay() {
        NightPlan late = plan("custom", 22 * 60, 7 * 60, 0);
        assertFalse(late.on(at(10, 21, 59), DELHI));
        assertTrue(late.on(at(10, 22, 0), DELHI));
        assertTrue(late.on(at(11, 6, 59), DELHI));
        assertFalse(late.on(at(11, 7, 0), DELHI));
        NightPlan day = plan("custom", 13 * 60, 15 * 60, 0);
        assertTrue(day.on(at(10, 14, 0), DELHI));
        assertFalse(day.on(at(10, 15, 0), DELHI));
        assertFalse("the same time twice is never", plan("custom", 600, 600, 0).on(at(10, 10, 0), DELHI));
    }

    @Test
    public void sunsetToSunriseInDelhi() {
        NightPlan sun = plan("sun", 0, 0, 0);
        assertFalse(sun.on(at(10, 17, 0), DELHI));   // sunset about 17:25
        assertTrue(sun.on(at(10, 17, 45), DELHI));
        assertTrue(sun.on(at(11, 6, 45), DELHI));    // sunrise about 07:05
        assertFalse(sun.on(at(11, 7, 30), DELHI));
        NightPlan nowhere = new NightPlan("sun", 0, 0, 600, 0, Double.NaN, Double.NaN);
        assertTrue(nowhere.on(at(10, 18, 31), DELHI));
        assertFalse(nowhere.on(at(11, 7, 1), DELHI));
    }

    @Test
    public void untilTomorrow() {
        NightPlan evening = plan("off", 0, 0, at(10, 20, 0));
        assertTrue(evening.on(at(10, 20, 0), DELHI));
        assertTrue(evening.on(at(11, 6, 0), DELHI));
        assertFalse(evening.on(at(11, 8, 0), DELHI));
        assertFalse("only the one night", evening.on(at(11, 20, 0), DELHI));
        assertFalse(evening.finished(at(11, 6, 0), DELHI));
        assertTrue(evening.finished(at(11, 8, 0), DELHI));
        assertFalse("pressed after midnight: this morning", plan("off", 0, 0, at(11, 1, 0)).on(at(11, 8, 0), DELHI));
        assertTrue("pressed in the morning: tomorrow's", plan("off", 0, 0, at(11, 9, 0)).on(at(12, 6, 0), DELHI));
        assertFalse("with a schedule, at its end", plan("custom", 1320, 300, at(10, 20, 0)).on(at(11, 5, 1), DELHI));
    }

    /** Seen from the app, with any schedule or none: it ends by itself and is never the schedule's own doing. */
    @Test
    public void aPreviewEndsByItself() {
        long at = at(10, 12, 0);
        NightPlan p = new NightPlan("off", 0, 0, 600, 0, 28.65, 77.23, at, 0);
        assertEquals(20000, p.previewLeft(at));
        assertEquals(1000, p.previewLeft(at + 19000));
        assertEquals(0, p.previewLeft(at + 20000));
        assertFalse("not on by the schedule", p.on(at, DELHI));
        assertFalse(p.finished(at + 19000, DELHI));
        assertTrue(p.finished(at + 20000, DELHI));
        assertEquals("the clock was turned back", 0, p.previewLeft(at - 60000));
        assertEquals(0, new NightPlan("off", 0, 0, 600, 0, 0, 0, 1000, 0).previewLeft(2000));
        assertEquals(0, plan("custom", 1320, 420, 0).previewLeft(at));
        NightPlan coming = new NightPlan("off", 0, 0, 600, 0, 28.65, 77.23, 0, at);
        assertEquals("only watched", 0, coming.previewLeft(at));
        assertFalse(coming.on(at, DELHI));
        assertFalse(coming.finished(at + 599000, DELHI));
        assertTrue(coming.finished(at + 600000, DELHI));
    }

    @Test
    public void offAndAnUnsetClock() {
        assertFalse(plan("off", 0, 0, 0).on(at(10, 23, 0), DELHI));
        assertTrue(plan("off", 0, 0, 0).finished(at(10, 23, 0), DELHI));
        assertFalse(plan("custom", 0, 1439, 0).on(1000000L, DELHI));
        assertEquals("off", plan("nonsense", 0, 0, 0).schedule);
        assertEquals(500, new NightPlan("off", 0, 0, 10, 0, 0, 0).warmth);
        assertEquals(900, new NightPlan("off", 0, 0, 1024, 0, 0, 0).warmth);
    }

    @Test
    public void whatTheScreenShows() {
        String plain = "  dataspace=Default sideband stream=0x0 hdr metadata types=0\n HWC Support: hdr10=true hlg=true dataspace=UNKNOWN (0)\n@@tv\nsessionStateMap: x\n  mCallbacks:\n@@end\n";
        assertNull(NightVideo.skip(plain));
        assertEquals("hdr", NightVideo.skip(plain.replace("dataspace=Default", "dataspace=BT2020_ITU_PQ (298188800)")));
        assertEquals("hdr", NightVideo.skip(plain.replace("dataspace=Default", "dataspace=BT2020_HLG")));
        assertEquals("hdr", NightVideo.skip(plain.replace("types=0", "types=1")));
        assertEquals("input", NightVideo.skip(plain.replace("sessionStateMap: x", "sessionStateMap: x\n  inputId: com.tv/.Hdmi/HW5")));
        assertEquals("unknown", NightVideo.skip(plain.replace("stream=0x0", "stream=0xb400007")));
        assertEquals("unknown", NightVideo.skip("Permission Denial\n@@tv\n@@end"));
        assertEquals("unknown", NightVideo.skip(null));
        assertEquals("unknown", NightVideo.skip("dataspace=Default\n@@tv\n"));
    }
}
