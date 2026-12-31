package com.gathin.tvhome;

import android.Manifest;
import android.accessibilityservice.AccessibilityService;
import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.PowerManager;
import android.os.Process;
import android.provider.Settings;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;

/**
 * Night light: a warmer picture in the evening, off unless TV Setup turns it on (night_light.json, taken up at once
 * with no restart). It runs in the TV's own launcher process, held by {@link NightLightService}, so the schedule needs
 * nothing else to be connected and goes on with any app in front.
 *
 * On a Xiaomi TV with the picture's own colour settings it lowers the blue gain ({@link NightColours}); on any other,
 * and in a Xiaomi picture mode that was never tried, it lays a capped tint over the screen ({@link NightOverlay}),
 * which changes no setting. Without the helper service it warms nothing, and only
 * puts back what it still owes.
 *
 * How each picture mode was is kept twice before the first change: in this app's private storage (synced), and in the
 * TV's own settings under {@link #NOTES}, which outlives the launcher itself, so TV Setup can put the colours back
 * after the launcher was removed.
 */
final class NightLight implements NightColours.Tv, NightColours.Store {
    static final String SETTINGS_FILE = "night_light.json", STATE_FILE = "night_light_state.json";
    /** Settings.Global, readable by the shell: the notes of {@link NightColours}. */
    static final String NOTES = "tvsetup_night_light";
    private static final String NOTES_FILE = "night_light_notes", TAG = "NightLight";
    private static final String[] KEYS = {"picture_mode", "picture_color_temperature", "picture_red_gain", "picture_green_gain",
            "picture_blue_gain"};
    private static final long OVERLAY_STEP_MS = 1000, OVERLAY_LOOK_MS = 5000;

    @SuppressLint("StaticFieldLeak")   // the application's context
    private static NightLight running;

    private final Context context;
    private final Handler work;
    private final Runnable tick = this::tick;
    private final ContentObserver observer;
    private final BroadcastReceiver screen = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            work.post(() -> {
                fresh = true;
                look(0);
            });
        }
    };

    // Everything below is used on the work thread only.
    private AccessibilityService service;
    private NightOverlay overlay;
    private float strength;
    private NightColours colours;
    private NightPlan plan;
    /** Just started or woke up: whatever is due is simply so, with no fade. */
    private boolean fresh = true, asked, watching;
    /** The untried picture mode being shown and since when, or -1; and whether it was night at the last turn. */
    private int untried = -1;
    private long untriedSince;
    private boolean wasOn, tinting;
    /** It's warm only because the app asked to see it. */
    private boolean preview;
    private String said;

    private NightLight(Context context) {
        this.context = context.getApplicationContext();
        HandlerThread thread = new HandlerThread("night-light", Process.THREAD_PRIORITY_BACKGROUND);
        thread.start();
        work = new Handler(thread.getLooper());
        observer = new ContentObserver(work) {
            @Override
            public void onChange(boolean self) {
                look(150);
            }
        };
    }

    // ---- From the rest of the launcher, on any thread

    /** Runs it if there is anything to do: settings from TV Setup, or colours still to put back. */
    static synchronized void start(Context context) {
        if (running == null) {
            File dir = Config.dir(context);
            boolean any = dir != null && new File(dir, SETTINGS_FILE).isFile() || new File(context.getFilesDir(), NOTES_FILE).isFile()
                    || !notes(context.getContentResolver()).isEmpty();
            if (!any) return;
            running = new NightLight(context);
        }
        running.look(0);
    }

    private static AccessibilityService helper;

    static synchronized void attach(AccessibilityService service) {
        helper = service;
        start(service);
        if (running != null) running.serviceIs(service);
    }

    static synchronized void detach(AccessibilityService service) {
        if (helper != service) return;
        helper = null;
        if (running != null) running.serviceIs(null);
    }

    static synchronized void fileChanged(Context context, String name) {
        if (!SETTINGS_FILE.equals(name)) return;
        start(context);
        if (running == null) return;
        if (helper != null) running.serviceIs(helper);
        running.work.post(running::settingsChanged);
    }

    private void serviceIs(AccessibilityService s) {
        work.post(() -> {
            if (service == s) return;
            if (overlay != null) overlay.show(0);
            strength = 0;
            service = s;
            overlay = s == null ? null : new NightOverlay(s);
            fresh = true;
            look(0);
        });
    }

    private void settingsChanged() {
        plan = null;
        asked = true;
        look(0);
    }

    private void look(long in) {
        work.removeCallbacks(tick);
        work.postDelayed(tick, in);
    }

    // ---- The work

    private void tick() {
        try {
            long next = turn(), left = plan.previewLeft(System.currentTimeMillis());
            if (next >= 0) work.postDelayed(tick, left > 0 ? Math.min(next, left + 20) : next);
        } catch (RuntimeException e) {
            Log.w(TAG, "stopped a turn: " + e);
            work.postDelayed(tick, NightColours.IDLE_MS);
        }
    }

    /** One turn. Returns the milliseconds until the next, or -1 when only a change starts it again. */
    private long turn() {
        if (plan == null) plan = readPlan();
        if (colours == null) colours = new NightColours(this, this, savedNotes());
        PowerManager power = context.getSystemService(PowerManager.class);
        long now = System.currentTimeMillis();
        boolean over = plan.finished(now, ZoneId.systemDefault());
        if (over && !colours.owes() && strength == 0) {
            watch(false);
            fresh = asked = wasOn = tinting = preview = false;
            untried = -1;
            say("off");
            return -1;
        }
        watch(true);
        if (!power.isInteractive()) {
            colours.away();
            return -1;   // the screen coming on starts it again
        }

        boolean due = plan.on(now, ZoneId.systemDefault()), previewed = preview;
        boolean on = service != null && (due || plan.previewLeft(now) > 0);
        preview = on && !due;
        // Only the schedule's own start and end take their minute. A preview comes and goes like a change by hand.
        if (asked) fresh = false;
        NightColours.Pace pace = fresh ? NightColours.Pace.NOW
                : asked || previewed && !on ? NightColours.Pace.QUICK : NightColours.Pace.SLOW;
        int[] shown = xiaomi() ? read() : null;
        boolean leave = shown != null && !colours.takes(shown[NightColours.MODE]);
        tinting = leave || !hasColours() && !colours.owes();
        long next;
        if (leave) {
            colours.away();
            // A film may be starting: nothing until the mode has settled, and tint() asks what is showing first.
            long at = android.os.SystemClock.elapsedRealtime();
            if (untried != shown[NightColours.MODE]) {
                untried = shown[NightColours.MODE];
                untriedSince = at;
                resume = wasOn;   // it was warm already, so the tint is simply there
                if (strength != 0 && overlay != null) overlay.show(0);
                strength = tintTo = 0;
            }
            if (NightColours.HDR.contains(shown[NightColours.MODE])) {   // no tint either
                tinting = false;
                wasOn = on;
                if (asked) colours.again();
                fresh = asked = false;
                say(on ? "skip-hdr" : colours.owes() ? "owes" : waiting(false, "off"));
                return NightColours.IDLE_MS;
            }
            if (at - untriedSince < NightColours.SURE_MS) return NightColours.SURE_MS - (at - untriedSince);
        }
        wasOn = on;
        if (!tinting) {
            if (strength != 0 && overlay != null) overlay.show(0);
            strength = tintTo = 0;
            colours.aim(on ? plan.warmth : 0, pace);
            if (untried >= 0) colours.atOnce();   // back from a mode with the tint: not the start or end of the night
            untried = -1;
            if (fresh) colours.atOnce();
            if (asked) colours.again();
            if (on && !permitted()) {
                say("permission");
                next = NightColours.IDLE_MS;
            } else {
                next = Math.max(20, colours.step(android.os.SystemClock.elapsedRealtime()));
                say(service == null && !"off".equals(colours.state) ? "helper" : waiting(on, colours.state));
            }
        } else {
            next = tint(on, pace);
        }
        fresh = asked = false;
        return Math.min(next, NightColours.IDLE_MS);
    }

    private String waiting(boolean on, String state) {
        return !on && "off".equals(state) ? plan.finished(System.currentTimeMillis(), ZoneId.systemDefault()) ? "off" : "waiting" : state;
    }

    private float tintFrom, tintTo;
    private boolean resume;
    private NightColours.Pace tintPace = NightColours.Pace.NOW;

    private long tint(boolean on, NightColours.Pace pace) {
        if (overlay == null) {
            say("helper");
            return NightColours.IDLE_MS;
        }
        String skip = on || strength > 0 ? skip() : null;
        if (skip != null) {
            overlay.show(strength = tintTo = 0);
            resume = true;
            say("skip-" + skip);
            return OVERLAY_LOOK_MS;
        }
        float to = on ? NightOverlay.strength(plan.warmth) : 0;
        if (to != tintTo) {
            tintFrom = strength;
            tintTo = to;
            tintPace = resume ? NightColours.Pace.NOW : pace;   // after an HDR film the tint is simply there again
        }
        if (fresh) tintPace = NightColours.Pace.NOW;
        resume = false;
        if (strength != to) {
            float by = Math.abs(to - tintFrom) / (tintPace == NightColours.Pace.SLOW ? 60 : tintPace == NightColours.Pace.QUICK ? 5 : 1);
            strength = strength < to ? Math.min(to, strength + by) : Math.max(to, strength - by);
            if (Math.abs(strength - to) < 0.001f) strength = to;
            overlay.show(strength);
            if (strength != to) {
                say("fading");
                return tintPace == NightColours.Pace.QUICK ? OVERLAY_STEP_MS / 5 : OVERLAY_STEP_MS;
            }
        }
        say(on ? "on" : colours.owes() ? "owes" : waiting(false, "off"));
        return on ? OVERLAY_LOOK_MS : NightColours.IDLE_MS;
    }

    private NightPlan readPlan() {
        JSONObject j = new JSONObject();
        try {
            File dir = Config.dir(context), f = dir == null ? null : new File(dir, SETTINGS_FILE);
            if (f != null && f.isFile()) j = new JSONObject(new String(read(f), StandardCharsets.UTF_8));
        } catch (Exception broken) {
            Log.w(TAG, "settings not read: " + broken);
        }
        double lat = j.optDouble("lat", Double.NaN), lon = j.optDouble("lon", Double.NaN);
        String city = j.optString("city", "");
        if ((Double.isNaN(lat) || Double.isNaN(lon)) && !city.isEmpty()) {
            // The place Home's weather already looked up for the same city.
            SharedPreferences weather = context.getSharedPreferences("weather", Context.MODE_PRIVATE);
            if (city.equals(weather.getString("city", ""))) {
                try {
                    lat = Double.parseDouble(weather.getString("lat", ""));
                    lon = Double.parseDouble(weather.getString("lon", ""));
                } catch (NumberFormatException notYet) {
                    lat = lon = Double.NaN;
                }
            }
        }
        return new NightPlan(j.optString("schedule", NightPlan.OFF), j.optInt("from", 22 * 60), j.optInt("to", 7 * 60),
                j.optInt("warmth", NightPlan.WARMTH), j.optLong("manual_at", 0), lat, lon, j.optLong("preview_at", 0),
                j.optLong("preview_ready", 0));
    }

    /** Listens to the picture settings and the screen, only while there is something to do. */
    private void watch(boolean on) {
        if (on == watching) return;
        watching = on;
        if (!on) {
            context.getContentResolver().unregisterContentObserver(observer);
            context.unregisterReceiver(screen);
            return;
        }
        for (String key : KEYS) {
            Uri uri = Settings.Global.getUriFor(key);
            context.getContentResolver().registerContentObserver(uri, false, observer);
        }
        IntentFilter f = new IntentFilter(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_TIME_CHANGED);
        f.addAction(Intent.ACTION_TIMEZONE_CHANGED);
        context.registerReceiver(screen, f);
    }

    /** Says what it's doing, for TV Setup to read; only when that changed. */
    private void say(String state) {
        boolean manual = plan != null && plan.manual(System.currentTimeMillis(), ZoneId.systemDefault());
        String way = tinting ? "tint" : "colours", line = state + ", " + way + (manual ? ", until tomorrow" : "") + (preview ? ", preview" : "");
        if (line.equals(said)) return;
        said = line;
        Log.i(TAG, line);
        File dir = Config.dir(context);
        if (dir == null) return;
        try {
            JSONObject j = new JSONObject().put("state", state).put("at", System.currentTimeMillis())
                    .put("way", way).put("manual", manual).put("preview", preview);
            write(new File(dir, STATE_FILE), j.toString());
        } catch (Exception e) {
            Log.w(TAG, "state not written: " + e);
        }
    }

    // ---- The TV's picture settings

    private boolean permitted() {
        return context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED;
    }

    /** Xiaomi's names and numbers mean this only on its own TVs; the Android emulator stands in for one in tests. */
    private static boolean xiaomi() {
        return "xiaomi".equalsIgnoreCase(Build.MANUFACTURER) || "ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE);
    }

    private boolean hasColours() {
        if (!xiaomi()) return false;
        int[] s = read();
        if (s == null) return false;
        for (int i = NightColours.RED; i <= NightColours.BLUE; i++) if (s[i] < 500 || s[i] > 1500) return false;
        return s[NightColours.TEMP] >= 0 && s[NightColours.TEMP] <= 3;
    }

    @Override
    public int[] read() {
        int[] out = new int[KEYS.length];
        try {
            for (int i = 0; i < KEYS.length; i++) out[i] = Settings.Global.getInt(context.getContentResolver(), KEYS[i]);
            return out;
        } catch (Settings.SettingNotFoundException none) {
            return null;
        }
    }

    @Override
    public boolean put(int what, int value) {
        if (what < NightColours.TEMP || what > NightColours.BLUE) return false;
        try {
            return Settings.Global.putInt(context.getContentResolver(), KEYS[what], value);
        } catch (RuntimeException refused) {
            return false;
        }
    }

    @Override
    public String skip() {
        try {
            java.lang.Process p = new ProcessBuilder("sh", "-c", NightVideo.READ).redirectErrorStream(true).start();
            StringBuilder out = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                for (String line; (line = r.readLine()) != null; ) out.append(line).append('\n');
            }
            p.waitFor();
            return NightVideo.skip(out.toString());
        } catch (IOException e) {
            return "unknown";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "unknown";
        }
    }

    @Override
    public long pause(long ms) {
        android.os.SystemClock.sleep(ms);
        return android.os.SystemClock.elapsedRealtime();
    }

    // ---- The notes: this app's own copy first, synced, then the TV's

    private static String notes(ContentResolver cr) {
        String s = Settings.Global.getString(cr, NOTES);
        return s == null || "null".equals(s) ? "" : s;
    }

    private String savedNotes() {
        String mine = "";
        try {
            File f = new File(context.getFilesDir(), NOTES_FILE);
            if (f.isFile()) mine = new String(read(f), StandardCharsets.UTF_8);
        } catch (IOException e) {
            Log.w(TAG, "own notes not read: " + e);
        }
        return NightColours.merge(mine, notes(context.getContentResolver()));
    }

    @Override
    public boolean save(String notes) {
        try {
            File f = new File(context.getFilesDir(), NOTES_FILE);
            if (notes.isEmpty()) {
                // The TV's copy goes first: with it gone and this one left, the mode is only checked once more.
                Settings.Global.putString(context.getContentResolver(), NOTES, "");
                return !f.exists() || f.delete();
            }
            write(f, notes);
            return Settings.Global.putString(context.getContentResolver(), NOTES, notes);
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "notes not saved: " + e);
            return false;
        }
    }

    private static void write(File f, String text) throws IOException {
        File tmp = new File(f.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
        if (!tmp.renameTo(f)) throw new IOException("not renamed");
    }

    private static byte[] read(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            for (int n; (n = in.read(chunk)) > 0; ) out.write(chunk, 0, n);
            return out.toByteArray();
        }
    }
}
