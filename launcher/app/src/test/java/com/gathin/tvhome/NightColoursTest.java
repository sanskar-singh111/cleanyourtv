package com.gathin.tvhome;

import org.junit.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** Night light on a TV that behaves like the Xiaomi one it was tried on: values per picture mode, "User" apart from the presets. */
public class NightColoursTest {
    private static final int T = NightColours.TEMP, R = NightColours.RED, G = NightColours.GREEN, B = NightColours.BLUE;

    /** One picture mode in the TV: the temperature chosen, each preset's own gains, and the gains under "User". */
    private static final class Picture {
        int temp;
        final Map<Integer, int[]> gains = new HashMap<>();

        Picture(int temp, int[] preset, int[] user) {
            this.temp = temp;
            gains.put(0, user);
            for (int i = 1; i <= 3; i++) gains.put(i, new int[]{1024, 1000 - i, 900 - i});
            if (temp != 0) gains.put(temp, preset);
        }

        String all() {
            StringBuilder b = new StringBuilder("t" + temp);
            for (int i = 0; i <= 3; i++) b.append(' ').append(Arrays.toString(gains.get(i)));
            return b.toString();
        }
    }

    private static final class FakeTv implements NightColours.Tv, NightColours.Store {
        final Map<Integer, Picture> pictures = new HashMap<>();
        final Set<Integer> written = new HashSet<>();
        int mode = 15, writes, writesWhileSkipped;
        String skip, kept = "";
        boolean refuseSave;
        /** Dies (throws) at this write, before or after it reached the TV. */
        int dieAt = -1;
        boolean afterwards;
        int saves, dieAtSave = -1;
        /** While the TV is changing modes: the mode whose values are still shown, or whose number is. */
        Integer oldValues, oldNumber;

        FakeTv() {
            pictures.put(15, new Picture(2, new int[]{1024, 1024, 1024}, new int[]{1024, 1024, 1024}));
            pictures.put(9, new Picture(3, new int[]{1024, 977, 816}, new int[]{1010, 990, 1100}));
            pictures.put(4, new Picture(2, new int[]{1024, 1024, 1024}, new int[]{900, 900, 900}));
        }

        @Override
        public int[] read() {
            Picture p = pictures.get(oldValues == null ? mode : oldValues);
            int[] g = p.gains.get(p.temp);
            return new int[]{oldNumber == null ? mode : oldNumber, p.temp, g[0], g[1], g[2]};
        }

        @Override
        public boolean put(int what, int value) {
            assertTrue("nothing is written while the TV changes modes", oldValues == null && oldNumber == null);
            if (dieAt == writes++ && !afterwards) throw new IllegalStateException("died");
            assertFalse("nothing is changed before it was noted", NightColours.parse(kept).get(mode) == null);
            if (skip != null) writesWhileSkipped++;
            written.add(mode);
            Picture p = pictures.get(mode);
            if (what == T) p.temp = value;
            else {
                // Changing a gain in a preset turns the TV to "User", which takes that preset's others along.
                if (p.temp != 0) {
                    p.gains.put(0, p.gains.get(p.temp).clone());
                    p.temp = 0;
                }
                p.gains.get(0)[what - R] = value;
            }
            if (dieAt == writes - 1) throw new IllegalStateException("died");
            return true;
        }

        @Override
        public String skip() {
            return skip;
        }

        @Override
        public boolean save(String notes) {
            if (dieAtSave == saves++) throw new IllegalStateException("died");
            if (refuseSave) return false;
            kept = notes;
            return true;
        }

        String all() {
            return pictures.get(15).all() + " | " + pictures.get(9).all() + " | " + pictures.get(4).all();
        }

        int blue() {
            return read()[B];
        }
    }

    /** Two modes it may change, for what happens between them. On a TV it is only {@link NightColours#TRIED}. */
    private static final Set<Integer> BOTH = new HashSet<>(Arrays.asList(9, 15));

    private long clock = 1000;
    private final FakeTv tv = new FakeTv();
    private final String before = tv.all();
    private NightColours night = new NightColours(tv, tv, "", BOTH);

    private void run(long ms) {
        long end = clock + ms;
        while (clock < end) clock += Math.max(20, Math.min(night.step(clock), end - clock));
    }

    private void restart() {
        night = new NightColours(tv, tv, tv.kept, BOTH);
    }

    @Test
    public void fadesInOverAboutAMinuteAndBackExactly() {
        night.aim(600, NightColours.Pace.SLOW);
        run(36000);
        assertTrue("half way: " + tv.blue(), tv.blue() < 950 && tv.blue() > 650);
        run(45000);
        assertArrayEquals(new int[]{15, 0, 1024, 1024, 600}, tv.read());
        assertEquals("on", night.state);
        int writes = tv.writes;
        run(3600000);
        assertEquals("nothing is written while it's simply on", writes, tv.writes);
        night.aim(0, NightColours.Pace.SLOW);
        run(30000);
        assertTrue("half way back: " + tv.blue(), tv.blue() < 950 && tv.blue() > 650);
        run(60000);
        assertEquals(before, tv.all());
        assertFalse(night.owes());
        assertEquals("", tv.kept);
    }

    /** As on a TV: every change it makes to a setting wakes it again 150 ms later, long before the next one is due. */
    @Test
    public void itsOwnChangesDoNotHurryTheFade() {
        for (int to : new int[]{600, 0}) {
            night.aim(to, NightColours.Pace.SLOW);
            long start = clock;
            while (clock - start < 180000) {
                int writes = tv.writes;
                long next = night.step(clock);
                if (to == 0 ? !night.owes() : "on".equals(night.state)) break;
                clock += tv.writes > writes ? 150 : Math.max(20, next);
            }
            long took = (clock - start) / 1000;
            assertTrue("to " + to + " took " + took + " s", took >= 50 && took <= 85);
        }
        assertEquals(before, tv.all());
    }

    @Test
    public void onlyTheModeShownIsWrittenAndEachIsRestoredOnItsOwn() {
        night.aim(600, NightColours.Pace.NOW);
        run(20000);
        assertEquals(new HashSet<>(Arrays.asList(15)), tv.written);
        tv.mode = 9;
        run(20000);
        assertArrayEquals("only blue differs from that mode's own Warm", new int[]{9, 0, 1024, 977, 600}, tv.read());
        night.aim(0, NightColours.Pace.NOW);
        run(30000);
        assertEquals("the mode shown is back", new FakeTv().pictures.get(9).all(), tv.pictures.get(9).all());
        assertTrue("the other one is still owed", night.owes());
        assertEquals("owes", night.state);
        restart();   // the TV was switched off for a week
        run(600000);
        assertTrue(night.owes());
        tv.mode = 15;
        run(30000);
        assertEquals(before, tv.all());
        assertFalse(night.owes());
    }

    @Test
    public void aModeItWasNeverTriedInIsLeftAlone() {
        tv.mode = 4;
        night.aim(600, NightColours.Pace.NOW);
        run(60000);
        assertEquals(before, tv.all());
        assertEquals("mode", night.state);
        assertEquals(0, tv.writes);
    }

    /** Where the tint is used instead: any mode but the tried ones, and never one that still has to be put back. */
    @Test
    public void itTakesTheTriedModesAndThoseItOwes() {
        assertTrue(night.takes(15) && night.takes(9));
        for (int mode : new int[]{0, 1, 4, 10, 14, 16, -1}) assertFalse("mode " + mode, night.takes(mode));
        NightColours owing = new NightColours(tv, tv, "v1|4:2,1024,1024,1024:900,900,900:0", BOTH);
        assertTrue("what it owes is put back first", owing.takes(4));
    }

    /** The real TV's HDR mode, before its layers say that it's HDR. */
    @Test
    public void onATvOnlyTheModeForHomeAndOrdinaryVideoIsChanged() {
        night = new NightColours(tv, tv, "");
        assertTrue(night.takes(9));
        assertFalse(night.takes(15));
        assertTrue(NightColours.HDR.contains(15) && !NightColours.HDR.contains(9));
        night.aim(600, NightColours.Pace.NOW);
        run(60000);
        assertEquals("mode", night.state);
        assertEquals(0, tv.writes);
        tv.mode = 9;
        run(20000);
        assertArrayEquals(new int[]{9, 0, 1024, 977, 600}, tv.read());
        tv.mode = 15;
        run(60000);
        assertEquals(new HashSet<>(Arrays.asList(9)), tv.written);
        night.aim(0, NightColours.Pace.NOW);
        tv.mode = 9;
        run(30000);
        assertEquals(before, tv.all());
        assertFalse(night.owes());
    }

    /** HDR starts before the TV has kept the last change: it comes back with an older blue, which is nobody's choice. */
    @Test
    public void anOlderValueAfterAModeThatIsNotLookedAtIsItsOwn() {
        for (int older : new int[]{608, 700, 816, 1100}) {
            FakeTv t = new FakeTv();
            t.mode = 9;
            String was = t.all();
            NightColours n = new NightColours(t, t, "");
            n.aim(600, NightColours.Pace.QUICK);
            long at = 1000;
            for (int i = 0; i < 40; i++) at += Math.max(20, n.step(at));
            assertEquals(600, t.blue());
            n.away();   // NightLight's turn while the TV is in mode 15
            t.pictures.get(9).gains.get(0)[2] = older;
            n.aim(0, NightColours.Pace.NOW);
            for (int i = 0; i < 40; i++) at += Math.max(20, n.step(at));
            assertEquals("older value " + older, was, t.all());
            assertFalse(n.owes());
        }
    }

    @Test
    public void nothingIsWrittenWithHdrOrAnInput() {
        for (String why : new String[]{"hdr", "input", "unknown"}) {
            tv.skip = why;
            night.aim(600, NightColours.Pace.SLOW);
            run(120000);
            assertEquals("skip-" + why, night.state);
            assertEquals(0, tv.writes);
            night.aim(0, NightColours.Pace.SLOW);
        }
        // It starts in the middle of a fade: not one more write, and it goes on afterwards.
        tv.skip = null;
        night.aim(600, NightColours.Pace.SLOW);
        run(20000);
        int writes = tv.writes;
        assertTrue(writes > 2);
        tv.skip = "hdr";
        run(300000);
        assertEquals(writes, tv.writes);
        night.aim(0, NightColours.Pace.SLOW);
        run(300000);
        assertEquals("not even to put it back", writes, tv.writes);
        tv.skip = null;
        run(120000);
        assertEquals(before, tv.all());
        assertEquals(0, tv.writesWhileSkipped);
    }

    @Test
    public void withoutANoteNothingIsChanged() {
        tv.refuseSave = true;
        night.aim(600, NightColours.Pace.NOW);
        run(300000);
        assertEquals(before, tv.all());
        assertEquals("unsaved", night.state);
    }

    /** Dies at every single write and every single save, before and after it, on the way in and on the way back. */
    @Test
    public void aCrashAnywhereStillEndsAsItWas() {
        for (int mode : new int[]{15, 9}) {
            for (int kind = 0; kind < 3; kind++) {
                for (int at = 0; at < 90; at++) {
                    FakeTv t = new FakeTv();
                    t.mode = mode;
                    if (kind == 2) t.dieAtSave = at;
                    else {
                        t.dieAt = at;
                        t.afterwards = kind == 1;
                    }
                    NightColours n = new NightColours(t, t, "", BOTH);
                    n.aim(600, NightColours.Pace.SLOW);
                    long now = 1000, off = 100000, end = 400000;
                    while (now < end) {
                        if (now > off) n.aim(0, NightColours.Pace.SLOW);
                        try {
                            now += Math.max(20, Math.min(n.step(now), 5000));
                        } catch (IllegalStateException died) {
                            t.dieAt = t.dieAtSave = -1;
                            n = new NightColours(t, t, t.kept, BOTH);
                            if (now <= off) n.aim(600, NightColours.Pace.NOW);
                        }
                    }
                    assertEquals("mode " + mode + ", kind " + kind + ", at " + at, before, t.all());
                    assertFalse(n.owes());
                }
            }
        }
    }

    /** Modes change at any moment, HDR comes and goes, it crashes now and then: afterwards every mode is as it was. */
    @Test
    public void aWildNightEndsAsItWas() {
        for (int seed = 0; seed < 3000; seed++) {
            Random r = new Random(seed);
            FakeTv t = new FakeTv();
            NightColours n = new NightColours(t, t, "", BOTH);
            long now = 1000;
            int goal = 0;
            long changed = 0;
            for (int i = 0; i < 400; i++) {
                int what = r.nextInt(40);
                if (what == 0) {
                    int from = t.mode;
                    t.oldValues = t.oldNumber = null;
                    t.mode = new int[]{15, 9, 4}[r.nextInt(3)];
                    int[] shown = t.read();
                    t.mode = from;
                    int[] old = t.read();
                    t.mode = shown[0];
                    // Two modes with the very same values can't be told apart while the number is still the old one.
                    boolean alike = Arrays.equals(Arrays.copyOfRange(shown, 1, 5), Arrays.copyOfRange(old, 1, 5));
                    t.oldValues = t.oldNumber = null;
                    if (from != t.mode && (alike || r.nextBoolean())) t.oldValues = from;
                    else if (from != t.mode) t.oldNumber = from;
                    changed = now + 200 + r.nextInt(1800);
                }
                if (now >= changed) t.oldValues = t.oldNumber = null;
                if (what == 1) t.skip = r.nextBoolean() ? "hdr" : null;
                if (what == 2) n.aim(goal = r.nextBoolean() ? 0 : 500 + r.nextInt(400), NightColours.Pace.values()[r.nextInt(3)]);
                if (what == 3) {
                    n = new NightColours(t, t, t.kept, BOTH);
                    n.aim(goal, NightColours.Pace.NOW);
                }
                now += Math.max(20, Math.min(n.step(now), 1 + r.nextInt(t.oldValues == null && t.oldNumber == null ? 6000 : 300)));
            }
            t.skip = null;
            t.oldValues = t.oldNumber = null;
            n.aim(0, NightColours.Pace.SLOW);
            for (int mode : new int[]{15, 9, 4}) {
                t.mode = mode;
                for (int i = 0; i < 200; i++) now += Math.max(20, Math.min(n.step(now), 5000));
            }
            assertEquals("seed " + seed, before, t.all());
            assertFalse(n.owes());
            assertEquals(0, t.writesWhileSkipped);
            assertFalse("the untried mode was written", t.written.contains(4));
        }
    }

    /** The TV switches modes before it has kept the last change: that mode comes back a little less warm, or not at all. */
    @Test
    public void aChangeTheTvLostWhenItSwitchedModesIsNotSomeonesChoice() {
        for (int lost : new int[]{700, 1023, 1024, 1100}) {
            FakeTv tv = new FakeTv();
            tv.pictures.get(15).gains.put(0, new int[]{1024, 1010, 1100});
            String before = tv.all();
            NightColours night = new NightColours(tv, tv, "", BOTH);
            long now = 1000;
            night.aim(600, NightColours.Pace.NOW);
            for (int i = 0; i < 40; i++) now += Math.max(20, night.step(now));
            assertEquals(600, tv.blue());
            tv.mode = 9;
            tv.pictures.get(15).gains.put(0, new int[]{1024, lost == 1100 ? 1010 : 1024, lost});
            for (int i = 0; i < 40; i++) now += Math.max(20, night.step(now));
            tv.mode = 15;
            for (int i = 0; i < 40; i++) now += Math.max(20, night.step(now));
            assertEquals("warm again, from " + lost, 600, tv.blue());
            tv.mode = 9;
            tv.pictures.get(15).gains.put(0, new int[]{1024, lost == 1100 ? 1010 : 1024, lost});
            night.aim(0, NightColours.Pace.NOW);
            for (int i = 0; i < 40; i++) now += Math.max(20, night.step(now));
            tv.mode = 15;
            for (int i = 0; i < 40; i++) now += Math.max(20, night.step(now));
            assertEquals("from " + lost, before, tv.all());
            assertFalse(night.owes());
        }
    }

    @Test
    public void aChoiceMadeDuringTheNightIsKept() {
        night.aim(600, NightColours.Pace.NOW);
        run(20000);
        Picture p = tv.pictures.get(15);
        p.temp = 1;   // Cool, in the TV's own Picture page
        run(60000);
        assertEquals("hands", night.state);
        assertEquals(1, p.temp);
        night.aim(0, NightColours.Pace.SLOW);
        run(60000);
        assertEquals("their choice stays", 1, p.temp);
        assertArrayEquals("and User is as it was", new int[]{1024, 1024, 1024}, p.gains.get(0));
        assertFalse(night.owes());
    }

    @Test
    public void redChangedByHandIsKeptAndBlueComesBack() {
        night.aim(600, NightColours.Pace.NOW);
        run(20000);
        tv.pictures.get(15).gains.get(0)[0] = 900;
        run(60000);
        assertEquals("hands", night.state);
        night.aim(0, NightColours.Pace.SLOW);
        run(60000);
        assertArrayEquals(new int[]{15, 0, 900, 1024, 1024}, tv.read());
        assertFalse(night.owes());
    }

    @Test
    public void askingAgainInTheAppTakesAModeUpAgain() {
        night.aim(600, NightColours.Pace.NOW);
        run(20000);
        tv.pictures.get(15).temp = 1;
        run(60000);
        night.again();
        night.aim(700, NightColours.Pace.QUICK);
        run(60000);
        assertEquals(700, tv.blue());
        night.aim(0, NightColours.Pace.NOW);
        run(60000);
        assertEquals(1, tv.pictures.get(15).temp);
        assertArrayEquals(new int[]{1024, 1024, 1024}, tv.pictures.get(15).gains.get(0));
    }

    @Test
    public void aPictureAlreadyWarmerIsNotMadeCooler() {
        tv.pictures.put(15, new Picture(0, null, new int[]{1024, 900, 560}));
        night.aim(600, NightColours.Pace.NOW);
        run(60000);
        assertEquals(0, tv.writes);
        assertEquals("on", night.state);
    }

    @Test
    public void userColoursComeBackToo() {
        tv.pictures.put(9, new Picture(0, null, new int[]{1001, 902, 803}));
        tv.mode = 9;
        String was = tv.pictures.get(9).all();
        night.aim(500, NightColours.Pace.NOW);
        run(60000);
        assertArrayEquals(new int[]{9, 0, 1001, 902, 500}, tv.read());
        night.aim(0, NightColours.Pace.NOW);
        run(60000);
        assertEquals(was, tv.pictures.get(9).all());
    }

    @Test
    public void notesReadBackAndMerge() {
        String a = "v1|9:3,1024,977,816:1010,990,1100:0|15:2,1024,1024,1024:-:1";
        assertEquals(a, NightColours.format(NightColours.parse(a).values()));
        assertEquals("", NightColours.format(NightColours.parse("null").values()));
        assertEquals("v1|15:2,1,2,3:-:0", NightColours.format(NightColours.parse("v1|x:y|15:2,1,2,3:-:0").values()));
        assertEquals("put back by TV Setup", "v1|9:3,1,2,3:4,5,6:2|15:2,1,2,3:4,5,6:0",
                NightColours.merge("v1|9:3,1,2,3:4,5,6:0", "v1|9:3,1,2,3:4,5,6:2|15:2,1,2,3:4,5,6:0"));
    }
}
