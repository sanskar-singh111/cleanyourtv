package com.gathin.tvhome;

import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Night light on Xiaomi TVs: lowers the picture's own blue gain, which keeps black black, and puts every picture mode
 * it touched back exactly as it was.
 *
 * The TV keeps a colour temperature (0 is "User", the others are presets) and three gains for each picture mode, and
 * shows those of the mode it is in. So:
 * - only the mode being shown is ever written, and only while the values are the ones last seen: if the TV moved on to
 *   another mode, nothing is written until that one has settled;
 * - how a mode was is saved before its first change ({@link Store}), including the gains that were under "User" before
 *   this borrowed them, and is forgotten only once the mode reads back as it was;
 * - a mode that isn't being shown keeps its note until the TV shows it again, that night or weeks later;
 * - if someone changes the colours themselves, this lets go of that mode for the night, and keeps their choice;
 * - before every change {@link Tv#skip} is asked, and with HDR, Dolby Vision or an HDMI input nothing is written;
 * - a gain under "User" is written only once its own value was seen there, or the TV had {@link #SETTLE_MS} to show it;
 * - what was put back counts only once the TV answered with the preset's own gains. While it restarts, the settings keep
 *   what is written but nothing takes it up, so then all of it is done again.
 *
 * One thing can't be seen from here: a TV that switches to a mode with exactly the same values, and says so only a
 * moment later. A write in that moment would reach the new mode. Writes happen only during a fade, so it is rare.
 *
 * Pure Java: {@link #step} is called again after the time it returns, or when a setting changed.
 */
final class NightColours {
    static final int MODE = 0, TEMP = 1, RED = 2, GREEN = 3, BLUE = 4;
    static final int USER = 0;
    /** The picture mode this may change: a real TV's for Home and ordinary video. Others may be for HDR. */
    static final Set<Integer> TRIED = Collections.singleton(9);
    /** That TV's mode for HDR. It is in it some seconds before Android's layers say so, so the mode alone counts. */
    static final Set<Integer> HDR = Collections.singleton(15);

    /** How long the five settings must hold still before they are believed: the TV writes them one after another. */
    static final long SETTLE_MS = 2500;
    /** Longer before a note is made or changed: two quick changes of mode can hide in one reading. */
    static final long SURE_MS = 6000;
    static final long STEP_MS = 2000, LOOK_AGAIN_MS = 15000, IDLE_MS = 60000;
    private static final int SLOW_STEPS = 30;
    /** A change by hand: this long in all, however long each look at the screen takes. */
    static final long QUICK_MS = 1500, QUICK_STEP_MS = 300;
    /** How often the TV is looked at while it brings up "User", and how long its gains must hold to be noted. */
    static final long GLANCE_MS = 25, HOLD_MS = 100;

    /** A schedule's start and end fade over about a minute; a change from the app is quick; waking up is at once. */
    enum Pace { SLOW, QUICK, NOW }

    interface Tv {
        /** {mode, temperature, red, green, blue}, or null when they can't be read. */
        int[] read();
        boolean put(int what, int value);
        /** Why nothing may be written now ("hdr", "input", "unknown"), or null. */
        String skip();
        /** Waits, and returns the time then, by the clock {@link #step} is given. */
        long pause(long ms);
    }

    interface Store {
        /** Keeps the notes so that they outlive this process and a power cut. False when they couldn't be kept. */
        boolean save(String notes);
    }

    /** How one picture mode was. */
    static final class Was {
        final int mode;
        int temp, red, green, blue;
        /** What was under "User" before this used it, or null until that's known. */
        int[] user;
        /** Someone changed the colours during the night: only put "User" back, and leave their choice. */
        boolean hands;
        /** Being put back: the gains first, then the temperature, so the right temperature means it's done. */
        boolean back;
        /** {@link #user} was noted at first sight: one of its gains may still be on its way. */
        boolean unsure;
        /** Put back by this, but not yet seen to have arrived. TV Setup, which checks that itself, leaves this off. */
        boolean open;
        /** Not kept: the TV was there to hear it when "User" got its own gains back. */
        boolean heard = true;

        Was(int mode, int temp, int red, int green, int blue) {
            this.mode = mode;
            this.temp = temp;
            this.red = red;
            this.green = green;
            this.blue = blue;
        }
    }

    private final Tv tv;
    private final Store store;
    private final Set<Integer> tried;
    private final Map<Integer, Was> was = new TreeMap<>();
    /** The blue last written in each mode by this process. */
    private final Map<Integer, Integer> mine = new HashMap<>();
    private int goal;
    private Pace pace = Pace.NOW;
    private int[] last;
    private long since;
    private int span = 0;
    /** Where and when a change by hand began. */
    private int from;
    private long began;
    /** When the fade's next change is due. Its own writes wake this too, long before that. */
    private long due;
    private int triesBack;
    private boolean retake;
    String state = "off";

    NightColours(Tv tv, Store store, String notes) {
        this(tv, store, notes, TRIED);
    }

    NightColours(Tv tv, Store store, String notes, Set<Integer> tried) {
        this.tv = tv;
        this.store = store;
        this.tried = tried;
        was.putAll(parse(notes));
    }

    /** [warmth] is the blue gain to go to, or 0 to put everything back. */
    void aim(int warmth, Pace pace) {
        if (warmth == goal) return;
        goal = warmth;
        this.pace = pace;
        span = 0;
        due = 0;
    }

    /** The next change is made at once: the TV just woke up, or this just started. */
    void atOnce() {
        pace = Pace.NOW;
    }

    /**
     * The TV is in a mode that isn't looked at here, or its screen is off. What it shows when it comes back may be older
     * than what was last written, so none of that is taken as known, or as someone's own choice.
     */
    void away() {
        last = null;
        mine.clear();
    }

    /** Asked for from the app: also take up a mode again that someone's own change had it let go of. */
    void again() {
        retake = true;
    }

    boolean owes() {
        return !was.isEmpty();
    }

    /** Whether a picture mode is this one's to change: one it was tried in, or one it still has to put back. */
    boolean takes(int mode) {
        return tried.contains(mode) || was.containsKey(mode);
    }

    /** One look, and at most one change. Returns the milliseconds until the next. */
    long step(long now) {
        int[] s = tv.read();
        if (s == null || s.length != 5) {
            state = "unreadable";
            last = null;
            return IDLE_MS;
        }
        // A mode that comes back may show an older value: the TV can switch before it has kept the last change. So what
        // this wrote there is no longer known, and anything it could have left counts as its own (ours).
        if (last == null || last[MODE] != s[MODE]) mine.remove(s[MODE]);
        if (last == null || !Arrays.equals(s, last)) {
            last = s;
            since = now;
        }
        if (now - since < SETTLE_MS) return SETTLE_MS - (now - since);

        Was w = was.get(s[MODE]);
        boolean want = goal > 0;
        if (w == null) {
            if (!want) return rest(was.isEmpty() ? "off" : "owes");
            if (!tried.contains(s[MODE])) return rest("mode");
            if (now - since < SURE_MS) return SURE_MS - (now - since);
            if (s[BLUE] <= goal) return rest("on");
            return open(s, now);
        }
        if (w.user == null) return opened(w, s, now);
        if (w.unsure) return sure(w, s, now);
        if (w.back) return putBack(w, s, now);
        if (!w.hands && !ours(w, s)) {
            if (now - since < SURE_MS) return SURE_MS - (now - since);
            letGo(w, s);
        }
        if (!want) {
            // Fade up to where it was, then put it back. What someone chose themselves is not faded.
            if (!w.hands && s[BLUE] < w.blue) return move(w, s, w.blue, now);
            return putBack(w, s, now);
        }
        if (w.hands) return retake ? putBack(w, s, now) : rest("hands");
        return move(w, s, Math.min(goal, w.blue), now);
    }

    private long rest(String state) {
        this.state = state;
        if (!"hands".equals(state)) retake = false;
        pace = Pace.NOW;   // whatever comes next (another mode, say) isn't the start or end of the night
        return IDLE_MS;
    }

    /** The first change to a mode: note how it is, then borrow "User". */
    private long open(int[] s, long now) {
        String skip = tv.skip();
        if (skip != null) return skipped(skip);
        if (!same(s)) return SETTLE_MS;
        Was w = new Was(s[MODE], s[TEMP], s[RED], s[GREEN], s[BLUE]);
        if (w.temp == USER) w.user = new int[]{w.red, w.green, w.blue};
        was.put(w.mode, w);
        if (!save()) {
            was.remove(w.mode);
            state = "unsaved";
            return IDLE_MS;
        }
        if (w.temp == USER) return move(w, s, Math.min(goal, w.blue), now);
        now = tv.pause(0);   // looking at the screen and keeping the note took a moment
        boolean asked = write(s, now, TEMP, USER);
        state = "fading";
        return asked ? borrow(w, now) : SETTLE_MS;
    }

    /**
     * "User" shows its own gains, often a bluer picture, until the ones from before are written over them. So this waits
     * for them here, notes them the moment they hold still, and puts the picture back as it looked. Only gains that
     * were seen to change are written. One that comes later is noted in {@link #sure}, and nothing fades before that.
     */
    private long borrow(Was w, long now) {
        int[] before = {w.red, w.green, w.blue}, seen = null;
        long end = now + SETTLE_MS, held = now;
        while (now < end) {
            now = tv.pause(GLANCE_MS);
            int[] s = tv.read();
            if (s == null || s.length != 5 || s[MODE] != w.mode || s[TEMP] != USER) return SETTLE_MS;
            int[] gains = {s[RED], s[GREEN], s[BLUE]};
            if (Arrays.equals(gains, before)) {
                seen = null;
                continue;
            }
            if (!Arrays.equals(gains, seen)) {
                seen = gains;
                held = now;
            }
            if (now - held < HOLD_MS) continue;
            w.user = gains;
            w.unsure = true;
            if (!save()) {
                w.user = null;
                w.unsure = false;
                state = "unsaved";
                return IDLE_MS;
            }
            last = s;
            lookAsBefore(w, s, now);
            return SETTLE_MS;
        }
        return 0;   // "User" looks the same, so nothing shows: opened() notes it
    }

    private void lookAsBefore(Was w, int[] s, long now) {
        int[] before = {w.red, w.green, w.blue};
        for (int i = 2; i >= 0; i--) {   // blue first: that is what shows
            if (s[RED + i] != before[i] && !write(s, now, RED + i, before[i])) return;
        }
    }

    /** "User" has held still for as long as anything has to: a gain that came after the others is noted now. */
    private long sure(Was w, int[] s, long now) {
        int[] before = {w.red, w.green, w.blue}, user = w.user.clone();
        if (s[TEMP] == USER) {
            for (int i = 0; i < 3; i++) if (s[RED + i] != before[i]) user[i] = s[RED + i];
        }
        boolean late = !Arrays.equals(user, w.user);
        if (late) {
            String skip = tv.skip();
            if (skip != null) return skipped(skip);
            if (!same(s)) return SETTLE_MS;
        }
        int[] first = w.user;
        w.user = user;
        w.unsure = late;
        if (!save()) {
            w.user = first;
            w.unsure = true;
            state = "unsaved";
            return IDLE_MS;
        }
        if (!late) return 0;
        lookAsBefore(w, s, now);
        return SETTLE_MS;
    }

    /** "User" was asked for: note its gains before changing them. */
    private long opened(Was w, int[] s, long now) {
        if (now - since < SURE_MS && s[TEMP] != USER) return SURE_MS - (now - since);
        if (s[TEMP] == USER) {
            w.user = new int[]{s[RED], s[GREEN], s[BLUE]};
            if (!save()) {
                w.user = null;
                state = "unsaved";
                return IDLE_MS;
            }
            return 0;
        }
        // Still on its own temperature, or someone chose another: nothing of ours is in this mode.
        was.remove(w.mode);
        save();
        return goal > 0 && s[TEMP] == w.temp ? LOOK_AGAIN_MS : 0;
    }

    /** What this leaves in a mode at any moment, a crash in the middle included. */
    private boolean ours(Was w, int[] s) {
        if (s[TEMP] != USER) return false;
        if (s[RED] != w.red && s[RED] != w.user[0] || s[GREEN] != w.green && s[GREEN] != w.user[1]) return false;
        Integer b = mine.get(w.mode);
        if (b != null) return s[BLUE] == b || s[BLUE] == w.user[2] && b == w.blue;
        return s[BLUE] == w.user[2] || s[BLUE] >= NightPlan.WARMEST && s[BLUE] <= w.blue;
    }

    /** Someone changed the colours: what they chose is how this mode was from now on. */
    private void letGo(Was w, int[] s) {
        w.hands = true;
        boolean blueIsMine = s[TEMP] == USER && Integer.valueOf(s[BLUE]).equals(mine.get(w.mode));
        w.temp = s[TEMP];
        w.red = s[RED];
        w.green = s[GREEN];
        if (!blueIsMine) w.blue = s[BLUE];
        if (w.temp == USER) w.user = new int[]{w.red, w.green, w.blue};
        save();
    }

    private long move(Was w, int[] s, int to, long now) {
        // Just borrowed, or cut off half way: first the same picture as before, or straight to the end when at once.
        boolean start = s[RED] != w.red || s[GREEN] != w.green || s[BLUE] > w.blue;
        int at = Math.min(s[BLUE], w.blue);
        if (!start && at == to) {
            mine.put(w.mode, to);
            return rest(goal > 0 ? "on" : "owes");
        }
        if (pace != Pace.NOW && now < due) return due - now;
        String skip = tv.skip();
        if (skip != null) return skipped(skip);
        int next = to;
        if (pace != Pace.NOW && span == 0) {
            span = Math.max(1, Math.abs(to - at));
            from = at;
            began = now;
        }
        if (pace == Pace.SLOW) {
            int by = Math.max(1, (int) Math.ceil(span / (double) SLOW_STEPS));
            next = start ? at : at < to ? Math.min(to, at + by) : Math.max(to, at - by);
        } else if (pace == Pace.QUICK) {
            // By the clock, not by steps: asking what is on the screen can take a slow TV as long as a step.
            long gone = Math.min(QUICK_MS, now - began + QUICK_STEP_MS);
            next = start ? at : from + (int) ((to - from) * gone / QUICK_MS);
        }
        if (!same(s)) return SETTLE_MS;
        state = "fading";
        if (s[RED] != w.red && !write(s, now, RED, w.red)) return IDLE_MS;
        if (s[GREEN] != w.green && !write(s, now, GREEN, w.green)) return IDLE_MS;
        if (s[BLUE] != next) {
            mine.put(w.mode, next);
            if (!write(s, now, BLUE, next)) return IDLE_MS;
        }
        settled(now);
        if (pace == Pace.NOW) return SETTLE_MS;
        long step = pace == Pace.SLOW ? STEP_MS : QUICK_STEP_MS;
        due = now + step;
        return step;
    }

    private long putBack(Was w, int[] s, long now) {
        int[] shown = {s[RED], s[GREEN], s[BLUE]}, before = {w.red, w.green, w.blue};
        boolean asItWas = s[TEMP] == w.temp && Arrays.equals(shown, before);
        if (asItWas && (w.back && w.heard || w.temp == USER)) return done(w);
        String skip = tv.skip();
        if (skip != null) return skipped(skip);
        if (!same(s)) return SETTLE_MS;
        state = "fading";
        if (!w.back) {
            // Someone chose a preset during the night: "User" still holds the warm gains, and is only written from "User".
            if (s[TEMP] != USER) {
                write(s, now, TEMP, USER);
                return SETTLE_MS;
            }
            w.back = w.open = true;
            if (!save()) {
                w.back = w.open = false;
                state = "unsaved";
                return IDLE_MS;
            }
        }
        if (++triesBack > 6) {
            state = "stuck";   // the TV doesn't take it: keep the note, and try again in a while
            triesBack = 0;
            return IDLE_MS;
        }
        if (s[TEMP] == USER && !Arrays.equals(shown, w.user)) {
            for (int i = 0; i < 3; i++) {
                if (shown[i] != w.user[i] && !write(s, now, RED + i, w.user[i])) return IDLE_MS;
            }
            return SETTLE_MS;
        }
        if (s[TEMP] != w.temp) {
            write(s, now, TEMP, w.temp);
            return SETTLE_MS;
        }
        if (!asItWas && Arrays.equals(shown, w.user)) {
            // The preset, still with the gains of "User": the TV isn't answering, so it may not have heard those either.
            if (now - since < SURE_MS) return SURE_MS - (now - since);
            w.heard = false;
        } else if (w.heard) {
            // The preset is back and "User" is as it was; the preset's own gains are the TV's to say.
            return done(w);
        } else {
            w.heard = true;   // it answers now: once more, to see what it has under "User"
            triesBack = 0;
        }
        write(s, now, TEMP, USER);
        return SETTLE_MS;
    }

    private long done(Was w) {
        was.remove(w.mode);
        mine.remove(w.mode);
        triesBack = 0;
        if (!save()) {
            was.put(w.mode, w);
            w.back = true;
            state = "unsaved";
            return IDLE_MS;
        }
        if (goal > 0) return 0;
        return rest(was.isEmpty() ? "off" : "owes");
    }

    private long skipped(String why) {
        state = "skip-" + why;
        return LOOK_AGAIN_MS;
    }

    /** Whether the TV still shows exactly [s]: asked again after skip(), which takes a moment. */
    private boolean same(int[] s) {
        return Arrays.equals(tv.read(), s);
    }

    private boolean write(int[] s, long now, int what, int value) {
        int[] at = tv.read();
        if (at == null || at[MODE] != s[MODE]) {   // it moved on: this value belongs to the other mode
            last = null;
            return false;
        }
        if (!tv.put(what, value)) {
            state = "refused";
            return false;
        }
        int[] next = last.clone();
        next[what] = value;
        last = next;
        since = now;
        return true;
    }

    /** What was just written is what will be read, so the next step needn't wait for the TV. */
    private void settled(long now) {
        since = now - SETTLE_MS;
    }

    private boolean save() {
        return store.save(format(was.values()));
    }

    String notes() {
        return format(was.values());
    }

    // ---- The notes, as one line: v1|mode:temp,r,g,b:user r,g,b or -:flags|... TV Setup reads the same.

    static String format(Collection<Was> all) {
        if (all.isEmpty()) return "";
        StringBuilder b = new StringBuilder("v1");
        for (Was w : all) {
            b.append('|').append(w.mode).append(':').append(w.temp).append(',').append(w.red).append(',').append(w.green)
                    .append(',').append(w.blue).append(':');
            if (w.user == null) b.append('-');
            else b.append(w.user[0]).append(',').append(w.user[1]).append(',').append(w.user[2]);
            b.append(':').append((w.hands ? 1 : 0) | (w.back ? 2 : 0) | (w.unsure ? 4 : 0) | (w.back && w.open ? 8 : 0));
        }
        return b.toString();
    }

    static Map<Integer, Was> parse(String line) {
        Map<Integer, Was> out = new TreeMap<>();
        if (line == null || !line.startsWith("v1|")) return out;
        for (String part : line.trim().substring(3).split("\\|")) {
            try {
                String[] f = part.split(":");
                String[] v = f[1].split(",");
                Was w = new Was(Integer.parseInt(f[0]), Integer.parseInt(v[0]), Integer.parseInt(v[1]), Integer.parseInt(v[2]),
                        Integer.parseInt(v[3]));
                if (!"-".equals(f[2])) {
                    String[] u = f[2].split(",");
                    w.user = new int[]{Integer.parseInt(u[0]), Integer.parseInt(u[1]), Integer.parseInt(u[2])};
                }
                int flags = Integer.parseInt(f[3]);
                w.hands = (flags & 1) != 0;
                w.back = (flags & 2) != 0;
                w.unsure = (flags & 4) != 0 && w.user != null;
                w.open = w.back && (flags & 8) != 0;
                w.heard = !w.open;   // cut off in the middle, perhaps because the TV was going down
                out.put(w.mode, w);
            } catch (RuntimeException broken) {
                // One broken note doesn't lose the others.
            }
        }
        return out;
    }

    /**
     * Both copies of the notes in one: a mode in either is still owed, and this app's own, [mine], knows best. Only
     * TV Setup marks a mode as put back in the TV's copy alone, after it did that itself.
     */
    static String merge(String mine, String tvs) {
        Map<Integer, Was> all = parse(tvs);
        for (Was w : parse(mine).values()) {
            Was other = all.put(w.mode, w);
            if (other != null && other.back) {
                w.back = true;
                w.open = other.open;
            }
        }
        return format(all.values());
    }
}
