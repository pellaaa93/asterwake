package dev.nxnative.android;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.ActivityOptions;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.system.Os;
import android.text.TextUtils;
import android.view.Display;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.List;

/** Keeps the Thor's secondary home out of the foreground while this game is visible. */
public final class ThorLowerScreen extends Activity {
    private static GameActivity game;
    private static ThorLowerScreen lower;
    private static final String MODEL = "AYN Thor", LOWER = "Screen-2";   // the device and its lower built-in screen's name in DisplayManager
    private static final String TOP = "thor_top";   // the extra of a start that moved to the top screen once already
    private static int triedTask = -1;   // the task this process last asked to move to the top screen
    static final String COVER_TITLE = "cover_title", COVER_PACK = "cover_pack";
    private static final int SAMPLE_MS = 250, HISTORY_MS = 60000;
    private GameActivity owner;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private Handler worker;
    private static HandlerThread workerThread;   // owned on the UI thread until the previous looper has returned
    private boolean resumed;
    private final Runnable sample = this::sampleStats;
    private DeviceReadings readings;
    private boolean devicePending, coverReady;
    private ImageView art;
    private CompanionPage companion;
    private LowerApps apps;   // open over the page
    private float[] rate;
    private long nextText;
    private boolean hadFrames;
    private TextView rates, times, device, cpuCap, driver;
    private FrameGraph graph;

    static boolean supported() {
        return MODEL.equals(Build.MODEL);
    }

    /** The Thor's own lower built-in screen: not the top one, and not an external, cast or virtual display (or any display on another device) */
    static boolean lowerScreen(String model, int displayId, String name) {
        return MODEL.equals(model) && displayId != Display.DEFAULT_DISPLAY && LOWER.equals(name);
    }

    private static boolean onLowerScreen(Activity a) {
        Display d = a.getDisplay();
        return d != null && lowerScreen(Build.MODEL, d.getDisplayId(), d.getName());
    }

    /**
     * onCreate (a new start) on the Thor's lower screen: this activity finishes with its task and its intent (action, data, extras) starts again on the top screen,
     * where the task is new, since a finishing task is not reused; true then, and onCreate stops at once. A start that already moved once (TOP) is left where it is
     */
    static boolean moveToTop(Activity a) {
        Intent from = a.getIntent();
        if (!onLowerScreen(a) || from.getBooleanExtra(TOP, false)) return false;
        Intent again = new Intent(from).putExtra(TOP, true).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | (from.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION)));
        if (!a.getSystemService(ActivityManager.class).isActivityStartAllowedOnDisplay(a, Display.DEFAULT_DISPLAY, again)) return false;
        a.finishAndRemoveTask();
        a.startActivity(again, ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle());
        return true;
    }

    /**
     * onConfigurationChanged of a running activity (singleTask) whose task Android moved to the lower screen, e.g. a start from the lower screen's home (onNewIntent
     * and onResume still see the top screen; the new display arrives with this configuration change, and configChanges keeps the activity): the task is sent back
     * to the top screen as it is (a start of itself, no extras: onNewIntent has nothing to do). Once per task until it reaches the top, so a refusal does not loop
     */
    static void keepOnTop(Activity a) {
        if (!onLowerScreen(a)) { triedTask = -1; return; }
        if (triedTask == a.getTaskId()) return;
        Intent back = new Intent(a, a.getClass()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (!a.getSystemService(ActivityManager.class).isActivityStartAllowedOnDisplay(a, Display.DEFAULT_DISPLAY, back)) return;
        triedTask = a.getTaskId();
        // From the application context: a start whose source is this very task is taken as "already on top" and does not move it (Android 13, checked on the Thor)
        a.getApplicationContext().startActivity(back, ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle());
    }

    static Display presentationDisplay(Activity activity) {
        if (!supported()) return null;
        DisplayManager manager = activity.getSystemService(DisplayManager.class);
        for (Display display : manager.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)) {
            if (lowerScreen(Build.MODEL, display.getDisplayId(), display.getName())) return display;
        }
        return null;
    }

    static void showFor(GameActivity owner) {
        if (owner.getDisplay().getDisplayId() != Display.DEFAULT_DISPLAY || game == owner) return;
        Display display = presentationDisplay(owner);
        if (display == null) return;
        Intent intent = new Intent(owner, ThorLowerScreen.class).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        if (!owner.getSystemService(ActivityManager.class).isActivityStartAllowedOnDisplay(owner, display.getDisplayId(), intent)) return;
        ActivityOptions options = ActivityOptions.makeBasic().setLaunchDisplayId(display.getDisplayId());
        game = owner;
        owner.startActivity(intent, options.toBundle());
    }

    static void release(GameActivity owner) {
        if (game != owner) return;
        game = null;
        if (lower == null) return;
        // No longer a window the keyboard sits over, at once, while this process lives: a cover the process takes down with it left the Thor's lower-screen keyboard
        // target on a dead window (no keyboard anywhere until a reboot). GameActivity.endProcess also waits for the cover to go (coverGone)
        lower.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
        lower.finishAndRemoveTask();
    }

    /** No cover: its destroy is done, and its window with it (ActivityThread removes the window in the same message, after onDestroy clears lower) */
    static boolean coverGone() { return lower == null; }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (game == null || game.isFinishing()) {
            finishAndRemoveTask();
            return;
        }
        lower = this;
        // Never focused, but a window the keyboard sits over (both flags: WindowState.canBeImeTarget). The Thor shows the soft keyboard on the lower screen, layered over
        // the top window there that may take one: without ALT_FOCUSABLE_IM that was the lower-screen home under this cover, so a game's text box got a hidden keyboard
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        int mode = Prefs.LOWER_OFF;
        if (onLowerScreen(this)) {
            String id = game.getIntent().getStringExtra("title_id");
            mode = CompanionFile.active(this, id) == null ? Prefs.lowerScreen(this) : Prefs.companionMode(this, id);
        }
        if (mode == Prefs.LOWER_COMPANION) {
            companion = new CompanionPage(this);
            setContentView(companion);
            return;
        }
        showMode(mode);
    }

    void companionUnavailable() {
        companion = null;
        if (game == null) return;
        // With Quiet lower screen off the cover was only there for the companion (GameActivity.onStart): the lower screen goes back to the player
        if (!Prefs.of(this).getBoolean(Prefs.gameKey("quiet_lower_screen", game.titleId()), true)) { release(game); return; }
        showMode(Prefs.lowerScreen(this));
        startWorker();
    }

    private void showMode(int mode) {
        if (mode == Prefs.LOWER_OFF) {
            View black = new View(this);
            black.setBackgroundColor(android.graphics.Color.BLACK);
            setContentView(black);
        } else {
            owner = game;
            if (mode == Prefs.LOWER_COVER) showCover();
            else showStats(owner.getIntent());
        }
        // Held: the player's apps. Touching this window, which takes no focus, leaves the keys with the game
        View page = findViewById(android.R.id.content);
        page.setOnClickListener(v -> Toast.makeText(this, R.string.lower_screen_hold, Toast.LENGTH_SHORT).show());
        page.setOnLongClickListener(v -> { showApps(); return true; });
    }

    private void showApps() {
        if (apps != null) return;
        apps = new LowerApps(this, this::hideApps);
        addContentView(apps, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void hideApps() {
        if (apps == null) return;
        ((ViewGroup) apps.getParent()).removeView(apps);
        apps = null;
    }

    private void showCover() {
        art = new ImageView(this);
        art.setBackgroundColor(Color.BLACK);
        art.setScaleType(ImageView.ScaleType.FIT_CENTER);
        setContentView(art);
    }

    private void loadCover(Handler session, Intent intent) {
        // A tile can launch an edition or a replacement pack with a different cover key.
        String title = intent.getStringExtra(COVER_TITLE), pack = intent.getStringExtra(COVER_PACK);
        Game g = new Game(title != null ? title : intent.getStringExtra("title_id"), intent.getStringExtra("name"),
                intent.getStringExtra("game"), pack != null ? pack : intent.getStringExtra("pack"));
        Bitmap cover = Covers.bitmap(this, g);
        if (cover != null) ui.post(() -> applyCover(session, cover));
        else GameMeta.loadControl(new File(g.gameDir), Edition.control(this, g), g.titleId,
                meta -> applyCover(session, meta.icon));
    }

    private void applyCover(Handler session, Bitmap cover) {
        if (!active(session) || cover == null) return;
        art.setImageBitmap(cover);
        coverReady = true;
    }

    private void showStats(Intent intent) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(Color.BLACK);
        int margin = Ui.dp(this, 16);
        box.setPadding(margin, margin, margin, margin);
        TextView title = text(box, 22);
        title.setSingleLine();
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setText(intent.getStringExtra("name"));
        rates = text(box, 18);
        times = text(box, 16);
        graph = new FrameGraph();
        box.addView(graph, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        text(box, 13).setText(R.string.lower_screen_graph);
        device = text(box, 16);
        cpuCap = text(box, 14);
        driver = text(box, 14);
        driver.setMaxLines(1);
        driver.setEllipsize(TextUtils.TruncateAt.END);
        setContentView(box);
        rate = new float[6];
    }

    private TextView text(LinearLayout box, int sp) {
        TextView text = new TextView(this);
        text.setTextColor(Color.WHITE);
        text.setTextSize(sp);
        box.addView(text);
        return text;
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        startWorker();
    }

    private void startWorker() {
        if (!resumed || workerThread != null || owner == null || game != owner || isFinishing()) return;
        workerThread = new HandlerThread("thor-lower", android.os.Process.THREAD_PRIORITY_BACKGROUND) {
            @Override public void run() {
                super.run();
                ui.post(() -> {
                    workerThread = null;
                    if (lower != null) lower.startWorker();
                });
            }
        };
        workerThread.start();
        Handler session = new Handler(workerThread.getLooper());
        worker = session;
        if (art != null) {
            if (!coverReady) {
                Intent intent = owner.getIntent();
                session.post(() -> loadCover(session, intent));
            }
            return;
        }
        readings = new DeviceReadings();
        devicePending = false;
        hadFrames = false;
        nextText = 0;
        rates.setText(R.string.lower_screen_waiting);
        times.setText(null);
        ui.post(sample);
    }

    @Override protected void onPause() {
        stopWorker();
        hideApps();   // one was opened
        super.onPause();
    }

    private void stopWorker() {
        resumed = false;
        ui.removeCallbacks(sample);
        if (worker != null) {
            worker.getLooper().quit();
            worker = null;
        }
    }

    private boolean active(Handler session) {
        return session != null && worker == session && game == owner && !isFinishing();
    }

    private void sampleStats() {
        if (!active(worker)) return;
        // The page can be resumed while the launcher is still checking the game. Native.start sets the build tag.
        if (Os.getenv("NX_BUILD_TAG") == null || !Native.fps(rate)) {
            if (hadFrames) {
                rates.setText(R.string.lower_screen_stale);
                times.setText(null);
                hadFrames = false;
            }
            ui.postDelayed(sample, 1000);   // keep checking once a second: a loading screen goes stale, then frames come back
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (driver.length() == 0) {
            String name = owner.readinessDriverName();
            driver.setText(getString(R.string.lower_screen_driver, TextUtils.isEmpty(name)
                    ? getString(R.string.lower_screen_unknown) : name));
        }
        hadFrames = true;
        graph.add(now, rate[2]);
        if (now >= nextText) {
            updateRates();
            requestDeviceReadings();
            nextText = now + 1000;
        }
        ui.postDelayed(sample, SAMPLE_MS);
    }

    private void updateRates() {
        String unknown = getString(R.string.lower_screen_unknown);
        rates.setText(getString(R.string.lower_screen_rates, rate[0], rate[1]));
        times.setText(getString(R.string.lower_screen_times, getString(R.string.lower_screen_ms, rate[2]),
                rate[5] >= 0 ? getString(R.string.lower_screen_ms, rate[5]) : unknown));
    }

    private void requestDeviceReadings() {
        if (devicePending) return;   // keep one reading in flight even if sysfs stalls
        devicePending = true;
        Handler session = worker;
        DeviceReadings reader = readings;
        session.post(() -> {
            reader.overlay.sampleDevice();
            int temp = reader.socTemperature();
            float load = reader.gameCpuLoad(SystemClock.elapsedRealtime()), cap = reader.overlay.mainCap();
            String battery = reader.overlay.batteryText();
            boolean warning = reader.overlay.thermalWarning();
            ui.post(() -> {
                if (!active(session)) return;
                devicePending = false;
                if (hadFrames) updateDevice(temp, load, cap, battery, warning);
            });
        });
    }

    private void updateDevice(int temp, float load, float cap, String battery, boolean warning) {
        String unknown = getString(R.string.lower_screen_unknown);
        NumberFormat percent = NumberFormat.getPercentInstance(getResources().getConfiguration().getLocales().get(0));
        device.setText(getString(R.string.lower_screen_device,
                temp == Integer.MIN_VALUE ? unknown : getString(R.string.lower_screen_celsius, temp),
                Float.isNaN(load) ? unknown : percent.format(load), battery == null ? unknown : battery));
        device.setTextColor(warning ? 0xFFFFBD80 : Color.WHITE);
        cpuCap.setVisibility(Float.isNaN(cap) ? View.GONE : View.VISIBLE);
        if (!Float.isNaN(cap)) cpuCap.setText(getString(R.string.lower_screen_cpu_cap, percent.format(cap)));
    }

    private final class DeviceReadings {
        final Overlay overlay = new Overlay(ThorLowerScreen.this);
        private List<File> socZones;
        private long cpuAt, cpuMillis;

        /** Hottest readable CPU or GPU thermal zone, in Celsius. */
        private int socTemperature() {
            if (socZones == null) {
                socZones = new ArrayList<>();
                File[] zones = new File("/sys/class/thermal").listFiles((dir, name) -> name.startsWith("thermal_zone"));
                if (zones != null) for (File zone : zones) {
                    try {
                        String type = Overlay.readText(new File(zone, "type"));
                        if ((type.startsWith("cpu") || type.startsWith("gpu")) && !type.contains("trip"))
                            socZones.add(new File(zone, "temp"));
                    } catch (IOException ignored) { }
                }
            }
            int hottest = Integer.MIN_VALUE;
            for (File zone : socZones) {
                long value = Overlay.readLong(zone);
                if (value > 1000) value /= 1000;
                if (value >= 0 && value < 200) hottest = Math.max(hottest, (int) value);
            }
            return hottest;
        }

        /** Share of all available cores used by this process since the previous reading. */
        private float gameCpuLoad(long now) {
            long used = android.os.Process.getElapsedCpuTime();
            float load = cpuAt == 0 ? Float.NaN
                    : (float) (used - cpuMillis) / (now - cpuAt) / Runtime.getRuntime().availableProcessors();
            cpuAt = now;
            cpuMillis = used;
            return load;
        }
    }

    private final class FrameGraph extends View {
        private static final float GUIDE_MS = 1000f / 30;
        private final long[] time = new long[HISTORY_MS / SAMPLE_MS + 1];
        private final float[] frame = new float[time.length];
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path trace = new Path();
        private int next, count;

        FrameGraph() {
            super(ThorLowerScreen.this);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Ui.dp(ThorLowerScreen.this, 2));
        }

        void add(long now, float ms) {
            time[next] = now;
            frame[next] = ms;
            next = (next + 1) % time.length;
            count = Math.min(count + 1, time.length);
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            if (count == 0) return;
            int oldest = (next + time.length - count) % time.length;
            long end = time[(next + time.length - 1) % time.length], start = end - HISTORY_MS;
            float max = 50;
            for (int i = 0; i < count; i++) {
                int j = (oldest + i) % time.length;
                if (time[j] >= start) max = Math.max(max, frame[j]);
            }
            float guide = getHeight() * (1 - GUIDE_MS / max);
            paint.setColor(0xFF505050);
            canvas.drawLine(0, guide, getWidth(), guide, paint);
            trace.rewind();
            long previous = start - HISTORY_MS;
            for (int i = 0; i < count; i++) {
                int j = (oldest + i) % time.length;
                if (time[j] < start) continue;
                float x = getWidth() * ((float) (time[j] - start) / HISTORY_MS);
                float y = getHeight() * (1 - frame[j] / max);
                if (time[j] - previous > 2 * SAMPLE_MS) trace.moveTo(x, y);
                else trace.lineTo(x, y);
                previous = time[j];
            }
            paint.setColor(0xFF80D7F5);
            canvas.drawPath(trace, paint);
        }
    }

    @Override protected void onStart() {
        super.onStart();
        if (companion != null) companion.start();
    }

    @Override protected void onStop() {
        if (companion != null) companion.stop();
        super.onStop();
    }

    @Override protected void onPostResume() {
        super.onPostResume();
        if (game != null) toFront(game);
    }

    /** The game's task to the front, and its screen with it: keys go to the screen in front */
    private static void toFront(GameActivity owner) {
        for (ActivityManager.AppTask task : owner.getSystemService(ActivityManager.class).getAppTasks()) {
            if (task.getTaskInfo().taskId == owner.getTaskId()) {
                task.moveToFront();
                break;
            }
        }
    }

    /** The lower screen is in front (GameActivity.keysBack): with this cover on it, which takes no key, they go back to the game. An app open over it keeps them */
    static void returnKeys(GameActivity owner) {
        if (game == owner && lower != null && lower.resumed) toFront(owner);
    }

    @Override protected void onDestroy() {
        stopWorker();
        if (lower == this) lower = null;
        super.onDestroy();
    }
}
