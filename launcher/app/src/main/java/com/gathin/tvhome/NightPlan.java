package com.gathin.tvhome;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * When Night light is on: a schedule (sunset to sunrise, or from-to), and "Turn on until tomorrow" on top of it.
 * Pure Java, so it runs in JVM tests. The TV's own clock and time zone decide; nothing else has to be connected.
 */
final class NightPlan {
    static final String OFF = "off", SUN = "sun", CUSTOM = "custom";
    /** The warmth is the blue gain, where 1024 is a neutral picture: 500 is the warmest, 900 the mildest. */
    static final int WARMEST = 500, MILDEST = 900, WARMTH = 600;
    /** Without a sunrise or sunset (no place, or a polar day): the sky's usual times, as WallpaperMood has them. */
    private static final int SUNRISE = 7 * 60, SUNSET = 18 * 60 + 30;
    /** A TV with no clock battery starts in 1970 or at its build date until the network tells it the time. */
    private static final long CLOCK_SET = 1735689600000L;   // 1 January 2025

    final String schedule;
    final int from, to, warmth;
    /** When "Turn on until tomorrow" was pressed, by the TV's clock, or 0. */
    final long manualAt;
    final double lat, lon;
    /** When TV Setup asked to see the warmth, by the TV's clock, or 0. It ends by itself, whatever becomes of the app. */
    final long previewAt;
    static final long PREVIEW_MS = 20000;
    /**
     * When a preview was said to be coming, or 0: nothing shows, but the picture is watched for a while, so that how it
     * is counts as known (NightColours.SURE_MS) by the time the first one is asked for.
     */
    final long readyAt;
    static final long READY_MS = 10 * 60000;

    NightPlan(String schedule, int from, int to, int warmth, long manualAt, double lat, double lon) {
        this(schedule, from, to, warmth, manualAt, lat, lon, 0, 0);
    }

    NightPlan(String schedule, int from, int to, int warmth, long manualAt, double lat, double lon, long previewAt,
              long readyAt) {
        this.schedule = SUN.equals(schedule) || CUSTOM.equals(schedule) ? schedule : OFF;
        this.from = Math.floorMod(from, 1440);
        this.to = Math.floorMod(to, 1440);
        this.warmth = Math.max(WARMEST, Math.min(MILDEST, warmth));
        this.manualAt = manualAt;
        this.lat = lat;
        this.lon = lon;
        this.previewAt = previewAt;
        this.readyAt = readyAt;
    }

    /** How much longer the warmth is shown because the app asked to see it, in milliseconds, or 0. */
    long previewLeft(long now) {
        return left(previewAt, PREVIEW_MS, now);
    }

    private static long left(long at, long lasts, long now) {
        if (now < CLOCK_SET || at <= 0 || now < at - 2000) return 0;   // the clock was turned back
        return Math.max(0, at + lasts - now);
    }

    private boolean placed() {
        return Math.abs(lat) <= 90 && Math.abs(lon) <= 180;   // false for NaN
    }

    private int[] sun(LocalDate day, ZoneId zone) {
        int[] t = placed() ? Sun.riseAndSet(day, lat, lon, zone) : null;
        return t == null ? new int[]{SUNRISE, SUNSET} : t;
    }

    private static long at(LocalDate day, int minutes, ZoneId zone) {
        // Sun's minutes can fall just outside the day where a time zone is far from its sun.
        return day.atStartOfDay().plusMinutes(minutes).atZone(zone).toInstant().toEpochMilli();
    }

    /** The night that starts on [day], as {start, end}, or null with no schedule. */
    private long[] night(LocalDate day, ZoneId zone) {
        if (SUN.equals(schedule)) return new long[]{at(day, sun(day, zone)[1], zone), at(day.plusDays(1), sun(day.plusDays(1), zone)[0], zone)};
        if (CUSTOM.equals(schedule) && from != to) return new long[]{at(day, from, zone), at(to > from ? day : day.plusDays(1), to, zone)};
        return null;
    }

    /**
     * When "Turn on until tomorrow", pressed at [manualAt], ends: at the schedule's own end the next morning, and with
     * no schedule at sunrise. A press before 4 in the morning still belongs to the evening before.
     */
    long manualEnd(ZoneId zone) {
        LocalDate evening = LocalDateTime.ofInstant(Instant.ofEpochMilli(manualAt), zone).minusHours(4).toLocalDate();
        for (int i = 1; ; i++) {
            LocalDate day = evening.plusDays(i);
            long end = at(day, CUSTOM.equals(schedule) && from != to ? to : sun(day, zone)[0], zone);
            if (end > manualAt || i == 3) return end;
        }
    }

    /** "Turn on until tomorrow" holds now. */
    boolean manual(long now, ZoneId zone) {
        return now >= CLOCK_SET && manualAt > 0 && now >= manualAt && now < manualEnd(zone);
    }

    /** On by the schedule or until tomorrow. A preview is apart from this. */
    boolean on(long now, ZoneId zone) {
        if (now < CLOCK_SET) return false;
        if (manual(now, zone)) return true;
        LocalDate today = LocalDateTime.ofInstant(Instant.ofEpochMilli(now), zone).toLocalDate();
        for (int d = -1; d <= 1; d++) {
            long[] n = night(today.plusDays(d), zone);
            if (n != null && now >= n[0] && now < n[1]) return true;
        }
        return false;
    }

    /** True when nothing will ever turn it on: no schedule, and any "until tomorrow" or preview is over. */
    boolean finished(long now, ZoneId zone) {
        return OFF.equals(schedule) && previewLeft(now) == 0 && left(readyAt, READY_MS, now) == 0
                && (manualAt <= 0 || now >= manualEnd(zone));
    }
}
