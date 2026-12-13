package dev.nxnative.android;

import android.app.ActivityManager;
import android.app.Application;
import android.app.ApplicationExitInfo;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.os.BatteryManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.PowerManager;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.AtomicFile;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The on-device job (ONDEVICE.md "The service and the screen"): a foreground service of type dataSync in its own process (:pack), started by the launcher's
 * "Prepare game". It runs the job's steps in order on one worker thread with a partial wake lock, posts an ongoing notification with the step's progress and a
 * Pause action, and goes on when the app is swiped away. Every change goes to job.json, so a killed process loses at most the step in hand (the translation not even
 * that): START_STICKY brings the service back and it resumes a job that was running; the launcher's Resume does the same after a reboot or a force stop.
 * <ul>
 * <li>Pause (the notification or the launcher): the tool is interrupted (the translation stops after the shader in hand), the job is written paused, the service
 *     stops and leaves a notification with Resume.</li>
 * <li>Battery below 20 % and not charging (PackPolicy): the tool is interrupted, the job waits (paused, wake lock released) and goes on by itself when charging. Each pause and
 *     each going on is a line in the step's log with the thermal status, the thermal headroom and the battery. Heat does not pause the job: a step that starts at thermal status
 *     SEVERE or worse uses one worker (PackPolicy.workers); a step already running keeps the workers it started with.</li>
 * <li>One of this app's games runs (Ondevice.gameRunning, looked at every 5 s, so also a game started from elsewhere and one whose process died): the tool is interrupted and
 *     the job waits like the battery pause, reason "play", so the game has the memory; it goes on by itself when the game ends. A sticky restart while a game runs does not
 *     count the ended start toward the step's failure (PackPolicy.killCounts), and a job that waits for a game is restarted like a running one.</li>
 * <li>Android 14+'s 6 hours a day for dataSync services (onTimeout): paused like Pause, reason "timeout"; the launcher's Resume, once the app is open, goes on.</li>
 * </ul>
 * The launcher binds with a Messenger (MSG_REGISTER with replyTo) and gets MSG_STATE messages, data "job" = job.json's text, as the job changes.
 */
public final class PackService extends Service {
    static final String ACTION_START = "dev.nxnative.android.pack.START", ACTION_PAUSE = "dev.nxnative.android.pack.PAUSE";
    static final String ACTION_RESUME_QUEUE = "dev.nxnative.android.pack.RESUME_QUEUE", ACTION_CANCEL_QUEUED = "dev.nxnative.android.pack.CANCEL_QUEUED";
    static final String EXTRA_AUTOMATIC = "automatic";
    static final String ACTION_GPU_RECHECK = "dev.nxnative.android.pack.GPU_RECHECK", EXTRA_RECHECK_REPLY = "recheck_reply";
    /** Go on anyway: the heat pause is lifted (PackPolicy) until the job stops in this service; EXTRA_FROM says who asked */
    static final String ACTION_GO_ON = "dev.nxnative.android.pack.GO_ON";
    static final String EXTRA_JOB = "job";
    /** ACTION_PAUSE's sender, for the logs (a job paused with reason "user"): notification, launcher or adb; missing = an intent from elsewhere */
    static final String EXTRA_FROM = "from";
    static final int MSG_REGISTER = 1, MSG_UNREGISTER = 2, MSG_STATE = 3;
    private static final String TAG = "nxpack", CHANNEL = "pack";
    private static final int NOTE = 1;
    /** Starts of one step the process may not live through before the job fails (Job.start) */
    private static final int MAX_STARTS = 2;
    /** How often the service looks whether one of this app's games runs (PackPolicy "play") */
    private static final long PLAY_POLL_MS = 5_000;
    /** A tool's "stage: <what it is doing now>" line (Job.stepNote) */
    private static final Pattern STAGE = Pattern.compile("^stage: (.+)$");

    private final List<Messenger> clients = new CopyOnWriteArrayList<>();
    private final Messenger messenger = new Messenger(new Handler(Looper.getMainLooper(), this::handle));
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Object lock = new Object();
    private NotificationManager nm;
    private PowerManager pm;
    private PowerManager.WakeLock wake;
    private PackEngine engine;
    private volatile Job job;
    private volatile Thread worker;
    private boolean gpuRecheckOnly;
    private android.os.ResultReceiver recheckReply;
    private static volatile PackService live;
    /** A Prepare job is running in this process (the engine takes one tool at a time: LayerService and the job share PackLock, which is what decides) */
    static boolean busy() { PackService s = live; return s != null && s.worker != null && s.worker.isAlive(); }
    private volatile String stopReason;   // user, timeout: the job pauses and the service stops
    private volatile String autoReason;   // battery, play: the job waits and goes on by itself
    private volatile OodleService.Session decoder;
    private java.util.function.Supplier<OodleService.Session> decoderSession;   // used on the split's worker thread

    // Called by embedded Python on the split worker's first decoder request.
    static String openOodle(String modules, String build, int logFd) {
        PackService service = live;
        if (service == null || service.decoderSession == null) return "split is no longer active";
        OodleService.Session previous = service.decoder;
        if (previous != null) {
            // A rejected native split starts the game decoder in a fresh process on the same socket.
            try { previous.finish(); } catch (IOException e) { return e.getMessage(); }
        }
        OodleService.Session session = service.decoderSession.get();
        service.decoder = session;
        if (service != live || service.autoReason != null || service.stopReason != null) return "split is no longer active";
        return session.open(modules, build, logFd);
    }

    private void stopDecoder() {
        OodleService.Session session = decoder;
        if (session != null) session.stop("split interrupted");
    }

    private volatile boolean inTool;
    private PrepareText.Failure failure;   // what the last step that failed said for the card (step() sets it with its reason; the worker thread only)
    private volatile boolean heatOverride;   // Go on anyway: the heat pause is lifted while this service runs the job
    private int batteryPct = 100, thermal;
    private boolean charging = true;
    private long lastNote, lastSave, lastSend;
    private final PowerManager.OnThermalStatusChangedListener thermalListener = s -> { thermal = s; policy(); };
    private final BroadcastReceiver batteryReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) { battery(i); policy(); }
    };
    private final Runnable playPoll = new Runnable() {
        @Override public void run() { policy(); main.postDelayed(this, PLAY_POLL_MS); }
    };

    @Override public void onCreate() {
        super.onCreate();
        live = this;
        nm = getSystemService(NotificationManager.class);
        pm = getSystemService(PowerManager.class);
        NotificationChannel ch = new NotificationChannel(CHANNEL, Tx.s(R.string.prepare_notification_channel), NotificationManager.IMPORTANCE_LOW);
        ch.setDescription(Tx.s(R.string.prepare_notification_channel_description));
        nm.createNotificationChannel(ch);
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nxnative:pack");
        wake.setReferenceCounted(false);
        engine = PackEngine.create(this);
        battery(android.os.Build.VERSION.SDK_INT >= 33 ? registerReceiver(batteryReceiver, new IntentFilter(Intent.ACTION_BATTERY_CHANGED), Context.RECEIVER_NOT_EXPORTED)
                : registerReceiver(batteryReceiver, new IntentFilter(Intent.ACTION_BATTERY_CHANGED)));
        thermal = pm.getCurrentThermalStatus();
        pm.addThermalStatusListener(getMainExecutor(), thermalListener);
        playPoll.run();
    }

    @Override public void onDestroy() {
        if (live == this) live = null;
        stopDecoder();
        main.removeCallbacks(playPoll);
        unregisterReceiver(batteryReceiver);
        pm.removeThermalStatusListener(thermalListener);
        if (wake.isHeld()) wake.release();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent i) { return messenger.getBinder(); }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        String path = intent == null ? null : intent.getStringExtra(EXTRA_JOB);
        if (ACTION_CANCEL_QUEUED.equals(action)) {
            List<String> waiting = queued(this);
            if (waiting.remove(path)) storeQueue(waiting, active(this));
            if (worker == null) stopSelf(startId);
            return worker == null ? START_NOT_STICKY : restartWithQueue();
        }
        if (ACTION_GO_ON.equals(action)) {
            String from = intent.getStringExtra(EXTRA_FROM);
            boolean running = worker != null && worker.isAlive();
            if (running && !heatOverride) {
                heatOverride = true;
                stepLog(job, "going on anyway: the heat pause is lifted (from " + (from != null ? from : "an intent without \"from\"") + "; " + readings() + ")");
                policy();
            }
            else if (worker == null) stopSelf(startId);
            return restartWithQueue();
        }
        if (ACTION_PAUSE.equals(action)) {
            String from = intent.getStringExtra(EXTRA_FROM);
            boolean running = worker != null && worker.isAlive();
            logPause(job, (from != null ? from : "an intent without \"from\"") + (running ? "" : ", nothing running"));
            if (running && (path == null || job.file.getPath().equals(path))) {
                requestStop("user");
                if (job != null && job.gpuPhase()) {
                    job.pauseGpuByUser();
                    save(job, true);
                }
            }
            else if (worker == null) {
                File remembered = Job.remembered(this);
                if (remembered != null && remembered.getPath().equals(intent.getStringExtra(EXTRA_JOB))) try {
                    Job saved = Job.read(remembered);
                    if (saved.interruptedGpuPass()) {
                        saved.pauseGpuByUser();
                        save(saved, true);
                    }
                } catch (IOException e) { Log.w(TAG, "pause: " + e.getMessage()); }
                stopSelf(startId);
                return START_NOT_STICKY;
            }
            return restartWithQueue();
        }
        boolean manual = ACTION_START.equals(action) && !intent.getBooleanExtra(EXTRA_AUTOMATIC, false);
        String remembered = active(this);
        List<String> waiting = queued(this);
        if (manual && path != null && (worker != null || !waiting.isEmpty() && !path.equals(remembered))) {
            if ((worker == null || !job.file.getPath().equals(path)) && !waiting.contains(path)) {
                Job queued = readJob(path);
                if (queued != null) {
                    waiting.add(path);
                    if (storeQueue(waiting, active(this)) && worker != null)
                        android.widget.Toast.makeText(this, Tx.s(R.string.prepare_name_queued, queued.name()), android.widget.Toast.LENGTH_SHORT).show();
                }
            }
            path = null;
        }
        if (worker != null) {
            if (ACTION_GPU_RECHECK.equals(action)) {
                android.os.ResultReceiver reply = recheckReply(intent);
                if (reply != null) reply.send(0, null);
            }
            startForeground(job);
            return restartWithQueue();
        }
        boolean resumeQueue = ACTION_RESUME_QUEUE.equals(action);
        boolean recovering = intent == null || resumeQueue;
        boolean fromQueue = resumeQueue || manual && path == null;
        File f = path != null ? new File(path) : recovering && remembered != null ? new File(remembered)
                : intent == null ? Job.remembered(this) : null;
        Job j = f == null ? null : readJob(f.getPath());
        long previousSave = j == null ? 0 : j.updated();
        // Before anything decides on apkChanged (go, the GPU recheck's eligibility, work()'s "translating them again"): a finished job whose shaders are of an older Vulkan
        // chain, in a pack whose library was kept for this one (a known transition or a sampled keep), is settled by that library; whatever the start was for goes on
        if (j != null) settleKept(j);
        boolean receiptOnly = ACTION_GPU_RECHECK.equals(action);
        android.os.ResultReceiver reply = receiptOnly ? recheckReply(intent) : null;
        // A queued home tile can be stale by the time the service receives it.
        boolean go = receiptOnly ? acceptGpuRecheck(j) && waiting.isEmpty() : j != null && (recovering
                ? recoverable(j, remembered != null)
                : !"done".equals(j.state()) || j.apkChanged() || j.needsPublishedGpuPass(this));
        if (ACTION_START.equals(action) && !manual && !waiting.isEmpty()) go = false;
        if (reply != null && !go) reply.send(0, null);
        if (go && "running".equals(j.state())) reportPackExit(j, previousSave);
        // A full import originally started sticky can be killed just after publishing its pack.
        // Keep its GPU checkpoint for Home even if Android already scheduled that first restart.
        if (go && intent == null && j.gpuPhase() && !j.apkChanged() && Ondevice.gameRunning(this)) {
            j.deferGpuForPlay();
            save(j, true);
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (go && intent == null) {
            boolean playing = Ondevice.gameRunning(this);
            stepLog(j, "going on after Android ended the job's process (a sticky restart; " + readings() + ")");
            if (!PackPolicy.killCounts(playing)) {
                stepLog(j, "a game runs: this end does not count toward the step's failure, and the job waits for the game");
                j.endedAll();
            }
        }
        if (!go) {
            if (fromQueue || intent == null && !waiting.isEmpty()) {
                if (j != null) Job.rememberCompleted(this, j);
                if (startNext()) return restartWithQueue();
            }
            // startForegroundService must be answered by startForeground even when there is nothing to do
            if (intent != null) startForeground(receiptOnly ? null : j);
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (!startForeground(receiptOnly ? null : j)) {
            // Android refused a foreground service here (a start from the background): the job stays as it is, the launcher's Resume starts it
            if (reply != null) reply.send(0, null);
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (!receiptOnly) storeQueue(waiting, j.file.getPath());
        prepareWorker(j, intent != null && !receiptOnly, receiptOnly, reply);
        worker.start();
        return restartWithQueue();
    }

    private android.os.ResultReceiver recheckReply(Intent intent) {
        return android.os.Build.VERSION.SDK_INT >= 33 ? intent.getParcelableExtra(EXTRA_RECHECK_REPLY, android.os.ResultReceiver.class)
                : (android.os.ResultReceiver) intent.getParcelableExtra(EXTRA_RECHECK_REPLY);
    }

    private static boolean recoverable(Job j, boolean remembered) {
        return !j.gpuUserPaused() && ("running".equals(j.state()) || remembered && "pending".equals(j.state())
                || "paused".equals(j.state()) && "play".equals(j.reason()));
    }

    private void prepareWorker(Job j, boolean userStart, boolean receiptOnly, android.os.ResultReceiver reply) {
        job = j;
        stopReason = null;
        heatOverride = false;   // asked again for each run of the job
        if (userStart) { j.resumeGpuByUser(); j.endedAll(); }
        Job.remember(this, j.file);
        recheckReply = reply;
        gpuRecheckOnly = receiptOnly || j.gpuRecheck() && !j.apkChanged() && j.next() < 0;
        worker = new Thread(this::work, "nxpack-job");
    }

    // The service's main thread is the only writer. Promote the next path and remove it from the waiting list in one commit.
    private static android.content.SharedPreferences queuePrefs(Context c) { return Prefs.open(c, "prepare_queue"); }

    static String active(Context c) { return queuePrefs(c).getString("active", null); }

    static List<String> queued(Context c) {
        List<String> paths = new ArrayList<>();
        try {
            org.json.JSONArray entries = new org.json.JSONArray(queuePrefs(c).getString("waiting", "[]"));
            for (int i = 0; i < entries.length(); i++) paths.add(entries.getString(i));
        } catch (org.json.JSONException e) {
            Log.e(TAG, "Could not read Prepare queue", e);
        }
        return paths;
    }

    private boolean storeQueue(List<String> paths, String active) {
        boolean saved = queuePrefs(this).edit().putString("waiting", new org.json.JSONArray(paths).toString()).putString("active", active).commit();
        if (!saved) Log.e(TAG, "Could not save Prepare queue");
        return saved;
    }

    private static Job readJob(String path) {
        try {
            return Job.read(new File(path));
        } catch (IOException e) {
            Log.w(TAG, "job: " + e.getMessage());
            return null;
        }
    }

    private boolean startNext() {
        List<String> waiting = queued(this);
        while (!waiting.isEmpty()) {
            Job next = readJob(waiting.remove(0));
            if (next == null) continue;
            settleKept(next);
            if ("done".equals(next.state()) && !next.apkChanged() && !next.needsPublishedGpuPass(this)) continue;
            if (!startForeground(next)) return false;
            // A sticky restart must recognize this job even if the process dies before its worker starts.
            next.resumeGpuByUser();
            next.endedAll();
            next.state("running", null, null);
            try { next.save(); }
            catch (IOException e) { Log.e(TAG, "Could not start queued Prepare", e); return false; }
            if (!storeQueue(waiting, next.file.getPath())) return false;
            prepareWorker(next, false, false, null);
            policy();
            worker.start();
            publish(next, true);
            return true;
        }
        storeQueue(waiting, null);
        return false;
    }

    // A waiting queue keeps the service sticky between jobs, but never overrides restartMode's not-sticky rule for a GPU pass: a death while a game runs must not
    // restart the packer (the panel's Resume starts the queue again then)
    private int restartWithQueue() {
        int mode = restartMode();
        return mode == START_NOT_STICKY || queued(this).isEmpty() ? mode : START_STICKY;
    }

    /** Home resumes a published GPU pass from disk. A death while a game runs must not restart the packer. */
    private int restartMode() {
        return gpuRecheckOnly || job != null && job.preparesGpu() && job.next() < 0 && !job.apkChanged()
                ? START_NOT_STICKY : START_STICKY;
    }

    /** Android 14+'s daily dataSync limit (6 h): pause cleanly and stop within the seconds Android gives (else it ends the app) */
    @Override public void onTimeout(int startId, int fgsType) {
        Job j = job;
        stepLog(j, "pausing: timeout: Android's daily limit for background work (6 h of dataSync) is reached; " + readings());
        if (j != null) {
            j.state("paused", "timeout", null);
            save(j, true);
        }
        requestStop("timeout");
        stopForeground(STOP_FOREGROUND_DETACH);
        if (j != null) nm.notify(NOTE, note(j));
        stopSelf();
    }

    private boolean startForeground(Job j) {
        try {
            startForeground(NOTE, note(j), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            return true;
        } catch (RuntimeException e) {   // ForegroundServiceStartNotAllowedException, or the type's time limit used up
            Log.w(TAG, "startForeground refused: " + e);
            if (j != null && !"done".equals(j.state())) {
                stepLog(j, "pausing: refused: Android did not let the job start in the background (" + e.getClass().getSimpleName() + ")");
                j.state("paused", "refused", null);
                save(j, true);
            }
            return false;
        }
    }

    /** A pause the user asked for, in logcat (nxpack) and in the current step's log (ondevice/logs/<step>.log): who asked and when */
    private void logPause(Job j, String from) { stepLog(j, "pause asked (from " + from + ")"); }

    private static AtomicFile packProcessFile(Job j) {
        return new AtomicFile(new File(j.dir(), "pack-process"));
    }

    private void recordPackProcess(Job j) {
        AtomicFile file = packProcessFile(j);
        FileOutputStream out = null;
        try {
            out = file.startWrite();
            String record = System.currentTimeMillis() + " " + Process.myPid();
            out.write(record.getBytes(StandardCharsets.US_ASCII));
            file.finishWrite(out);
        } catch (IOException e) {
            file.failWrite(out);
            Log.w(TAG, "record pack process", e);
        }
    }

    private void reportPackExit(Job j, long previousSave) {
        AtomicFile file = packProcessFile(j);
        if (!file.getBaseFile().isFile()) return;
        try {
            String[] record = new String(file.readFully(), StandardCharsets.US_ASCII).split(" ", 2);
            if (record.length != 2) return;
            long started = Long.parseLong(record[0]);
            int pid = Integer.parseInt(record[1]);
            // The saved job must belong to the run that wrote this record.
            if (started <= 0 || started < j.created() || started > previousSave || pid <= 0) return;
            ActivityManager am = getSystemService(ActivityManager.class);
            if (am == null) return;
            String process = Application.getProcessName();
            ApplicationExitInfo exit = null;
            // A PID can be reused. Take its first matching exit after the job's last save.
            for (ApplicationExitInfo e : am.getHistoricalProcessExitReasons(getPackageName(), pid, 0)) {
                if (e.getPid() == pid && process.equals(e.getProcessName()) && e.getTimestamp() >= previousSave
                        && (exit == null || e.getTimestamp() < exit.getTimestamp())) exit = e;
            }
            if (exit == null) {
                stepLog(j, "the build was interrupted; Android has no matching exit record for pack process " + pid);
                return;
            }
            String reason;
            switch (exit.getReason()) {
                case ApplicationExitInfo.REASON_CRASH_NATIVE: reason = "native crash"; break;
                case ApplicationExitInfo.REASON_CRASH: reason = "Java crash"; break;
                case ApplicationExitInfo.REASON_LOW_MEMORY: reason = "low memory"; break;
                default: reason = "reason " + exit.getReason(); break;
            }
            String description = exit.getDescription();
            stepLog(j, "pack process " + pid + " ended (" + reason + ", status " + exit.getStatus()
                    + (description == null || description.isEmpty() ? "" : ", " + description) + ")");
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "read pack process exit", e);
        }
    }

    /** One line, with the time, in logcat (nxpack) and in the current step's log (ondevice/logs/<step>.log) */
    private void stepLog(Job j, String what) {
        String line = "[pack] " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(new Date()) + " " + what;
        Log.i(TAG, line);
        if (j == null) return;
        int i = j.current();
        if (i < 0) return;
        File logs = new File(j.dir(), "logs");
        try {
            logs.mkdirs();
            Files.write(new File(logs, Job.STEPS[i] + ".log").toPath(), (line + "\n").getBytes(StandardCharsets.UTF_8),
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException e) {
            Log.w(TAG, "step log: " + e);
        }
    }

    private void requestStop(String reason) {
        stopReason = reason;
        stopDecoder();
        if (inTool) engine.interrupt();
        synchronized (lock) { lock.notifyAll(); }
        Thread w = worker;
        // a tool that does not stop within 20 s goes with the process: every step is restartable, and the job says paused
        main.postDelayed(() -> {
            if (w != null && w.isAlive() && worker == w) {
                Job j = job;
                stepLog(j, "the tool did not stop within 20 s of the " + reason + " pause: ending the process (the step runs again on Resume)");
                if (j != null) {
                    j.state("paused", reason, null);
                    save(j, true);
                    stopForeground(STOP_FOREGROUND_DETACH);
                    nm.notify(NOTE, note(j));
                }
                Process.killProcess(Process.myPid());
            }
        }, 20_000);
    }

    // ---- Battery and heat ----

    private void battery(Intent i) {
        if (i == null) return;
        int level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1), scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        if (level >= 0 && scale > 0) batteryPct = level * 100 / scale;
        charging = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
    }

    /** The thermal headroom now (getThermalHeadroom: 1.0 is SEVERE), NaN when the phone has none or it was asked less than a second ago */
    private float headroom() {
        try {
            return pm.getThermalHeadroom(0);
        } catch (RuntimeException e) {
            return Float.NaN;
        }
    }

    private String readings() { return PackPolicy.readings(batteryPct, charging, thermal, headroom()); }

    /** The automatic pause (PackPolicy): below 20 % on battery, or while one of this app's games runs (not in the GPU pass, which waits for play its own way). Heat does not pause: a step started hot uses one worker */
    private void policy() {
        Job j = job;
        boolean playing = !gpuRecheckOnly && (j == null || !j.gpuPhase()) && Ondevice.gameRunning(this);
        String r = PackPolicy.reason(batteryPct, charging, thermal, autoReason, heatOverride, playing);
        String was = autoReason;
        autoReason = r;
        boolean working = worker != null && worker.isAlive();
        if (r != null && !r.equals(was)) {
            String why = r.equals("battery") ? "battery below " + PackPolicy.BATTERY_MIN + " % and not charging"
                    : r.equals("play") ? "a game of this app runs, so it has the memory; the job goes on when it ends" : "thermal status " + PackPolicy.thermalName(thermal);
            if (working) stepLog(j, "pausing: " + r + ": " + why + "; " + readings());
            else Log.i(TAG, "pausing: " + r + " (no job running): " + readings());
            stopDecoder();
            if (inTool) engine.interrupt();
        }
        if (r == null && was != null) {
            if (working) stepLog(j, "going on after the " + was + " pause: " + readings());
            else Log.i(TAG, "going on: " + readings());
            synchronized (lock) { lock.notifyAll(); }
        }
    }

    // ---- The job ----

    /**
     * Deletes the split's kept scan results (Job.splitScan, in the app's own storage) of every game but this job's, as the job starts: one job runs at a time,
     * so no other game's split can resume from them before a job of that game starts again (after Forget, or a job whose folder went: a few hundred MB).
     * Decided from the job that runs, read from its job.json, never from the remembered path: shared storage that is briefly unreadable deletes nothing.
     */
    private void dropOtherSplitScans(Job j) {
        String keep = j.splitScan(this).getName();
        if (keep.isEmpty()) return;
        File[] games = j.splitScan(this).getParentFile().listFiles();
        if (games != null) for (File g : games) if (!g.getName().equals(keep)) {
            Log.i(TAG, "deleting the kept split results of another game: " + g);
            Job.deleteTree(g);
        }
    }

    /** Job.settleKeptChain, saved and logged: the job's shader step counts as done by the pack's kept library, so no run of it translates the whole set again */
    private void settleKept(Job j) {
        String old = j.settleKeptChain();
        if (old == null) return;
        stepLog(j, "the job's shaders are from the Vulkan chain " + old + ", but the pack's library of " + BuildConfig.NX_DMSH_VK_CHAIN
                + " was kept for this one (known transition or sampled keep): not translating them again");
        try {
            j.save();
        } catch (IOException e) {
            Log.e(TAG, "job.json: " + e);
        }
    }

    private boolean acceptGpuRecheck(Job j) {
        if (j == null || !j.homeGpuPass(this) || Ondevice.gameRunning(this)) return false;
        File other = Job.remembered(this);
        if (other != null && !other.equals(j.file) && other.isFile()) try {
            if (!"done".equals(Job.read(other).state())) return false;
        } catch (IOException e) { return false; }
        return true;
    }

    private void work() {
        Thread self = Thread.currentThread();
        Job j = job;
        wake.acquire(7 * 3600_000L);
        boolean ownsPython = !gpuRecheckOnly;
        if (ownsPython) PackLock.beginJob();
        try {
            recordPackProcess(j);
            // A job of a game this app version does not include (a job.json an APK with its profile made: the launcher remembers it across installs): its steps would
            // run with no profile in tools.zip and stop at an error no one can act on. One sentence instead, and no Retry (the card shows none for FIX_NONE)
            String missing = Profile.missing(j.titleId(), j.name());
            if (gpuRecheckOnly) {
                if (missing == null) runGpuRecheck(j);
                return;
            }
            if (missing != null) {
                stepLog(j, "not started: " + missing);
                j.fail(PrepareText.notIncluded(missing));
                save(j, true);
                return;
            }
            if (j.buildKey() != null) {
                DumpLayout.Found now = DumpLayout.find(j.dump(), false, j.program());
                if (now.error != null || now.profile == null || !j.buildKey().equals(now.profile.buildKey) || !j.titleId().equals(now.titleId)) {
                    String error = now.error == null ? Tx.s(R.string.prepare_imported_changed) : now.error;
                    j.fail(new PrepareText.Failure(error, "", PrepareText.FIX_RETRY));
                    save(j, true);
                    return;
                }
            }
            if (j.buildKey() != null) {
                Profile p = j.profile();
                if (p != null && !new File(new File(p.gamesDir, j.titleId()), "game.tsv").isFile()) j.stepState("rewrite", "pending");
                if (j.next() < 0 && !j.publishedPack()) j.stepState("pack", "pending");
                if (p == null || p.shaderInputs.isEmpty()) {
                    j.stepState("split", "pending");
                    j.stepState("shaders", "pending");
                    j.stepState("pack", "pending");
                }
            }
            if (j.needsPublishedGpuPass(this)) {
                // A completed import may predate offline compute preparation. Its translator
                // intermediates have already been removed. Use the published library directly.
                PackLock.endJob();
                ownsPython = false;
                j.state("running", null, null);
                save(j, true);
                if (finishGpu(j)) j.state("done", null, null);
                save(j, true);
                return;
            }
            dropOtherSplitScans(j);
            if (j.apkChanged()) {
                stepLog(j, "checking the previous version’s shaders for reuse");
                j.resetChainSteps();
                j.deleteResults(this);
                Job.deleteTree(new File(j.dir(), "lib"));
            }
            if (j.keptLibraryEndsReset()) {   // reset for the chain, but the pack is complete and plays a library kept for this chain: nothing to translate
                stepLog(j, "the pack is complete and its library of " + BuildConfig.NX_DMSH_VK_CHAIN + " was kept for this chain: the job's remaining steps ("
                        + Job.STEPS[j.next()] + " on) are recorded done from the pack, nothing is translated");
                j.endWithKeptLibrary();
            }
            ranNow.clear();
            retriedRewrite = false;
            dropMissing(j, "before it goes on");
            j.state("running", null, null);
            save(j, true);
            int i;
            while ((i = j.next()) >= 0) {
                if (!waitWhileAuto(j)) break;
                if (!waitForLayer(j, Job.STEPS[i])) break;
                String s = Job.STEPS[i];
                j.stepState(s, "running");
                int starts = j.start(s);
                save(j, true);
                if (starts > MAX_STARTS) {   // twice ended by Android inside this step (START_STICKY brought it back): stop instead of looping
                    stepLog(j, "stopping: the step was ended by Android " + (starts - 1) + " times before it finished (most likely for memory); " + readings());
                    j.ended(s);
                    j.stepState(s, "pending");
                    j.fail(PrepareText.killed(Job.stepText(i), starts - 1, s.equals("rewrite") ? "2.7" : "1.5"));
                    save(j, true);
                    break;
                }
                failure = null;
                String fail = step(j, i);
                j.ended(s);
                boolean published = j.preparesGpu() && s.equals("pack") && fail == null;
                if (stopReason != null && !published) { j.stepState(s, "pending"); break; }
                // interrupted by the policy (which may have cleared since): wait if it still holds, then run the step again
                if (fail != null && (autoReason != null || fail.equals("interrupted"))) { j.stepState(s, "pending"); continue; }
                if (fail != null) {
                    j.stepState(s, "pending");
                    stepLog(j, "failed: " + fail);
                    j.fail(failure != null ? failure : new PrepareText.Failure(PrepareText.capital(fail) + ".", "", PrepareText.FIX_RETRY));
                    if (PrepareText.FIX_UPDATE.equals(j.fix())) j.failApk(Job.installed(this));   // this install cannot do it; another one may
                    save(j, true);
                    break;
                }
                j.stepState(s, "done");
                ranNow.add(s);
                if (s.equals("rewrite")) j.codeModules(Outputs.codeModules(j.pack()));   // what the pack step and a later check of this step look for
                save(j, true);
                if (s.equals("split")) Job.deleteTree(j.splitScan(this));   // recorded done: the scan results are no longer needed
            }
            if (j.next() < 0) {
                if (j.preparesGpu() && !j.gpuCompleteFor(this)) {
                    PackLock.endJob();
                    ownsPython = false;
                    if (!finishGpu(j)) { save(j, true); return; }
                }
                j.state("done", null, null);
                // the split and the translation results are not needed once the library is in the pack
                try {
                    Outputs.delete(new File(j.dir(), "split"));
                } catch (IOException e) {
                    Log.w(TAG, "split: " + e.getMessage());
                }
                Job.deleteTree(j.splitScan(this));
                j.deleteResults(this);
                Job.deleteTree(new File(j.dir(), "lib"));
            } else if (stopReason != null) {
                j.state("paused", stopReason, null);
                stepLog(j, "paused: " + stopReason + " (" + Job.reasonText(stopReason) + ")");
            }
            save(j, true);
        } catch (Exception e) {
            Log.e(TAG, "job", e);
            j.fail(PrepareText.crashed(Job.stepText(j.current()), String.valueOf(e)));
            save(j, true);
        } finally {
            if (ownsPython) PackLock.endJob();
            if (wake.isHeld()) wake.release();
            main.post(() -> finished(self));
        }
    }

    private void runGpuRecheck(Job j) throws InterruptedException {
        if (j.buildKey() != null) {
            DumpLayout.Found now = DumpLayout.find(j.dump(), false, j.program());
            if (now.error != null || now.profile == null || !j.buildKey().equals(now.profile.buildKey) || !j.titleId().equals(now.titleId)) return;
        }
        if (!j.publishedPack()) return;
        if (j.needsPublishedGpuPass(this)) {
            j.startGpuRecheck();
            save(j, true);
            if (!finishGpu(j)) { save(j, true); return; }
        } else if (!j.interruptedGpuPass() || !j.gpuCompleteFor(this)) {
            return;   // a stale request must never claim completion
        } else j.finishGpu();
        j.state("done", null, null);
        save(j, true);
    }

    /** New GPU preparation processes after one that ended or ran out of room, before the job says it did not finish */
    private static final int GPU_AGAIN = 24;

    /** Only an acknowledged native success completes the optional pass. The published pack stays playable through every outcome. */
    private boolean finishGpu(Job j) throws InterruptedException {
        int again = 0;
        File scope = GpuCacheLease.scope(getNoBackupFilesDir(), j.titleId(), j.buildKey());
        while (waitWhileAuto(j)) {
            if (gameNeedsGpu(j, scope)) {
                j.stepNote("pack", getString(R.string.prepare_gpu_wait_game));
                j.deferGpuForPlay();
                if (stopReason != null) j.state("paused", stopReason, null);
                return false;
            }
            if (!wake.isHeld()) wake.acquire(7 * 3600_000L);
            j.stepNote("pack", getString(R.string.prepare_gpu));
            save(j, true);
            GpuPrepareService.Result gpu = GpuPrepareService.run(this, j,
                    () -> stopReason != null || autoReason != null || gameNeedsGpu(j, scope));
            stepLog(j, gpu.message);
            if (stopReason != null) break;
            if (gpu.complete) { j.finishGpu(); return true; }
            if (gpu.again && again++ < GPU_AGAIN) continue;   // (a shader whose compile ended the process is left out by the next one)
            if (!gpu.cancelled) {
                j.fail(new PrepareText.Failure(getString(R.string.prepare_gpu_failed), gpu.message, PrepareText.FIX_RETRY));
                return false;
            }
        }
        j.state("paused", stopReason, null);
        return false;
    }

    private boolean gameNeedsGpu(Job j, File scope) {
        return GpuCacheLease.playRequested(scope) || Ondevice.gameRunning(this);
    }

    /**
     * Waits while a shader layer build (LayerService, a game's shaders built while it plays) runs in this process: the two would run tools in one Python at once (PackLock). The
     * build is asked to stop (PackEngine.interrupt, every 2 s until it has: the translation stops after the shader in hand, its results stay for the next build), and the card
     * says {@link PackLock#WAITING}. An interrupt that lands only after the build ended can stop this job's next tool: that step then runs again, as after any interrupt.
     * → false when the job is to stop (Pause) meanwhile
     */
    private boolean waitForLayer(Job j, String step) throws InterruptedException {
        if (!PackLock.layerRunning()) return stopReason == null;
        stepLog(j, "a shader build of a game being played runs in this process: it is asked to stop after the shader in hand, and the job waits for it");
        j.stepNote(step, PackLock.WAITING);
        save(j, true);
        while (stopReason == null) {
            engine.interrupt();
            if (PackLock.awaitLayerEnd(2000)) { stepLog(j, "the shader build ended: the job goes on"); return stopReason == null; }
        }
        return false;
    }

    private void finished(Thread completed) {
        if (worker != completed) return;
        worker = null;
        finished();
    }

    private void finished() {
        Job j = job;
        publish(j, true);
        if (!"timeout".equals(stopReason) && !queued(this).isEmpty()) {
            if (j != null) Job.rememberCompleted(this, j);
            if (recheckReply != null) { recheckReply.send(0, null); recheckReply = null; }
            if (startNext()) return;
        }
        storeQueue(queued(this), null);
        stopForeground(recheckReply == null ? STOP_FOREGROUND_DETACH : STOP_FOREGROUND_REMOVE);
        if (j != null && recheckReply == null) nm.notify(NOTE, note(j));
        if (recheckReply != null) { recheckReply.send(0, null); recheckReply = null; }
        stopSelf();
    }

    /** Waits while the policy pauses the job; false when the job is to stop */
    private boolean waitWhileAuto(Job j) throws InterruptedException {
        if (autoReason == null) return stopReason == null;
        if (wake.isHeld()) wake.release();
        String shown = null;
        boolean yield = "play".equals(autoReason);   // no tool runs while a game plays: its shader layer builds meanwhile (PackLock.yieldJob); the step loop's waitForLayer stops it after
        if (yield) PackLock.yieldJob();
        try {
            synchronized (lock) {
                String r;
                while ((r = autoReason) != null && stopReason == null) {
                    if (!r.equals(shown)) {   // the card and the notification: why, the readings, and whether Go on anyway applies
                        shown = r;
                        j.state("paused", r, null);
                        j.reasonDetail(readings(), PackPolicy.canOverride(r, thermal));
                        save(j, true);
                    }
                    lock.wait(30_000);
                }
            }
        } finally {
            if (yield) PackLock.reclaimJob();
        }
        if (stopReason != null) return false;
        wake.acquire(7 * 3600_000L);
        j.state("running", null, null);
        save(j, true);
        return true;
    }

    /** The open descriptors of the .nup files used where they are, by stand-in path: opened once per process, kept for its life (the tools duplicate them) */
    private static final java.util.Map<String, android.os.ParcelFileDescriptor> nupFds = new java.util.HashMap<>();

    /** A descriptor of a picked .nup for the tools (PickedNup.descriptor: a plain sentence when the app can no longer open it) */
    private int nupFd(File dump) throws IOException {
        synchronized (nupFds) {
            android.os.ParcelFileDescriptor p = nupFds.get(dump.getAbsolutePath());
            if (p == null) nupFds.put(dump.getAbsolutePath(), p = PickedNup.descriptor(this, dump));
            return p.getFd();
        }
    }

    /** Runs step i; null when it is done, else why it failed */
    private String step(Job j, int i) throws IOException {
        String s = Job.STEPS[i];
        if (s.equals("identify")) {
            DumpCheck.Result r = DumpCheck.check(j.dump(), false, j.tryAnyway(), j.program());
            if (!r.ok()) {
                failure = new PrepareText.Failure(r.error, r.detail, r.otherBuild ? PrepareText.FIX_ANYWAY : PrepareText.FIX_RETRY);
                return r.error;
            }
            if (!r.titleId.equals(j.titleId()) || r.version != j.version()) return "the dump changed: it is now " + r.titleId + " " + r.version;
            j.stepProgress(s, 1, 1, "identify");
            return null;
        }
        File od = j.dir(), dump = j.dump(), pack = j.pack();
        Profile profile = j.profile();
        if (profile == null) return Tx.s(R.string.prepare_imported_profile_missing);
        boolean generated = profile.generated;
        if (generated && (j.codeOnly() || profile.gamesDir == null)) return Tx.s(R.string.prepare_imported_full_required);
        File profileDir = generated ? new File(profile.gamesDir, j.titleId()) : null;
        String v = String.valueOf(j.version());
        // The update's RomFS and main: folders of the dump, or (a .nup) <file>.nup:update/<version>/romfs and …/exefs/main (base/… for version 0), which the
        // tools take where they take the folders (android/NUP.md "Naming a package"); the dump itself goes to pack_android.py as it is, folder or .nup
        String upRomfs = DumpCheck.versionPath(dump, j.version(), "romfs"), upMain = DumpCheck.versionPath(dump, j.version(), "exefs/main");
        if (j.program() > 0) {   // program n (pack_android.py --program): its own main with program 0's newest RomFS, its "conorig", which the Mac's split reads for it too
            File pd = DumpLayout.programDir(dump, j.program());
            if (pd == null) { j.stepState("identify", "pending"); return "interrupted"; }   // the dump changed: the identify step says how (DumpCheck)
            upRomfs = DumpCheck.versionPath(dump, DumpLayout.newest(dump), "romfs");
            upMain = new File(pd, "exefs/main").getPath();
        }
        File split = new File(od, "split"), splitTmp = new File(od, "split.tmp"), splitScan = j.splitScan(this), xlate = j.results(this), lib = new File(od, "lib");
        String tool;
        String[] argv;
        List<String> selected = null;
        String keysFrom = ShaderLibs.SELECTED;   // where the shaders step's key list comes from, for its log line
        boolean lacksOptional = false;   // the dump lacks shaders its profile names in shader_optional.tsv (below): see DMSH_VK_REQUIRE_ALL
        String otherVersionsNote = null;   // the line for a dump that lacks only other listed versions' shaders (ShaderLibs.otherVersionsLine), for the step's log
        // The tools' arguments: the in-process forms (pack_android.py --in-process: the rewriter in the same Python; shader_split.py with J=1 below: no process pool;
        // vk_android_build.py with the translator and the validator as libraries, XLATE / SPIRV_VAL below; the app's process must not fork, ONDEVICE.md "No subprocesses").
        // The split is resumable by RomFS file: its scan results are kept in the app's own storage (Job.splitScan, DM_SPLIT_RESUME, shader_split.py ScanCache) and a rerun scans only the files
        // that have none; it writes its outputs into split/ at its end, which counts as complete only once its marker is written after them (Outputs: no folder is
        // renamed on shared storage, where MediaProvider may refuse it).
        // The shaders step is resumable by shader: each result is a file in the app's own storage (Job.results, DMSH_VK_RESULTS) and a rerun skips the shaders that have one; it writes the
        // library (lib/v-<DMSH_VK_CHAIN>/) from the results at its end. The pack step copies the library into the pack (--shader-cache)
        switch (s) {
            case "rewrite":
                tool = "scripts/pack_android.py";
                argv = j.rewriteArgs();
                break;
            case "split":
                // only outputs a stopped run may have half written: the split writes them all at its end; what it kept is in Job.splitScan. The marker goes first
                Outputs.begin(split);
                Job.deleteTree(splitTmp);   // left by an older build, which wrote into split.tmp/ and renamed it
                tool = generated ? "scripts/split_android.py" : "dm/gfx/tools/shader_split.py";
                argv = new String[] {upRomfs, upMain, new File(split, "pkg").getPath(),
                        new File(split, "shader_map.tsv").getPath(), new File(split, "shader_facts.tsv").getPath(), new File(split, "shader_pairs.tsv").getPath(),
                        new File(split, "pso_pairs.tsv").getPath()};
                break;
            case "shaders": {
                // the split went (a finished job deletes it; an APK update then translates again), or it is not complete (no marker; also an older build's split/): split first
                if (!Outputs.complete(split) || generated && profile.shaderInputs.isEmpty()) {
                    j.stepState("split", "pending");
                    return "interrupted";
                }
                // Try anyway: the split need not be the profile's list byte for byte; vk_android_build.py still finds each shader by its key, and with DMSH_VK_REQUIRE_ALL=0 (below)
                // writes the library without the shaders this build of the game lacks, counted in one [RED] line of shaders.log
                String bad = j.tryAnyway() ? null : splitMatchesProfile(j, split);
                if (bad != null) return bad;
                tool = "dm/gfx/tools/vk_android_build.py";
                argv = new String[] {"--target", "vulkan", new File(split, "pkg").getPath(), lib.getPath()};
                // a profile with a selected set (shader_seen.tsv): only its keys, with their paired pixel shaders, as the Mac's selected build (android/SHADERS.md "Selected shaders")
                selected = selection(j);
                // a split without some of the profile's optional shaders (shader_optional.tsv, splitMatchesProfile): the key list is the map's (or the selection's) other
                // keys, so vk_android_build.py with DMSH_VK_REQUIRE_ALL=1 neither stops on them nor passes a shader that did not build
                // (or the shaders only another version in the profile's shader_versions has, ShaderLibs.otherVersionKeys: a dump of one of the versions the tables are the union of)
                List<String> absent = generated || j.tryAnyway() || engine.simulated() ? null
                        : ShaderLibs.absentOptional(new File(PackNative.repo(), "dm/games/" + j.titleId()), new File(split, "shader_map.tsv"), j.version());
                if (absent != null) {
                    if (selected == null) selected = new java.util.ArrayList<>(new java.util.TreeSet<>(ShaderLibs.mapKeys(new File(PackNative.repo(), "dm/games/" + j.titleId() + "/shader_map.tsv"))));
                    selected.removeAll(absent);
                    lacksOptional = !absent.isEmpty();
                    keysFrom = "shader_map.tsv without " + absent.size() + " of " + ShaderLibs.OPTIONAL;
                    File prof = new File(PackNative.repo(), "dm/games/" + j.titleId());
                    java.util.Set<String> theirs = ShaderLibs.otherVersionKeys(prof, j.version());
                    theirs.retainAll(absent);
                    if (!theirs.isEmpty()) {   // one plain line, in logcat and in the step's log (scripts/pack_android.py prints the same)
                        String line = ShaderLibs.otherVersionsLine(theirs.size(), ShaderLibs.mapKeys(new File(prof, "shader_map.tsv")).size(), ShaderLibs.otherVersions(prof, j.version()), j.version());
                        Log.i(TAG, "shaders: " + line);
                        otherVersionsNote = line;
                        keysFrom = "shader_map.tsv without " + absent.size() + " shaders of other versions of the game";
                    }
                }
                if (selected != null && selected.isEmpty()) return "the profile's " + ShaderLibs.SELECTED + " names none of the shaders of its shader_map.tsv";
                // a split that kept the code of another selection (DM_SPLIT_SELECTED below; an older app's set): split again
                if (!splitHolds(split, selected)) {
                    Outputs.delete(split);
                    j.stepState("split", "pending");
                    return "interrupted";
                }
                if (selected != null) {
                    String[] a = java.util.Arrays.copyOf(argv, argv.length + selected.size());
                    for (int k = 0; k < selected.size(); k++) a[argv.length + k] = selected.get(k);
                    argv = a;
                }
                break;
            }
            case "pack": {
                // the code and the library it takes may have gone since their steps were recorded done (the pack folder went with an uninstalled app, BananaNative
                // issue #3): those steps run again first, instead of pack_android.py --keep-code stopping at a missing module
                List<String> gone = dropMissing(j, "before the pack step");
                if (!gone.isEmpty()) {
                    for (String g : gone) if (ranNow.contains(g)) {   // made in this very run and gone already: something else deletes it, a rerun would loop
                        String why = "the " + g + " step's outputs are gone right after it finished (pack folder " + pack + ")";
                        failure = new PrepareText.Failure("The app's files for " + j.name() + " went missing while it prepared the game. Tap Retry.", why, PrepareText.FIX_RETRY);
                        return why;
                    }
                    return "interrupted";   // work() sets this step pending and goes on with the first step not done
                }
                tool = "scripts/pack_android.py";
                argv = j.programArgs(new String[] {dump.getPath(), "--version", v, "--out", pack.getPath(), "--shader-cache", j.shaderCache().getPath(), "--shader-pkg", new File(split, "pkg").getPath(), "--keep-code", "-j", "1", "--in-process",
                        "--made-by", "app " + BuildConfig.VERSION_NAME});   // the pack's own marker: the launcher updates its code by itself when only the tools change (Ondevice.ownPack)
                // a code-only job (Job.codeOnly) makes a valid pack with no shader library: it takes a current one from the cache when there is one, else packs without
                // (pack_android.py --optional-shaders); the game builds its shaders while it plays (android/SHADERS.md "Prepare without shaders")
                if (j.codeOnly()) {
                    argv = java.util.Arrays.copyOf(argv, argv.length + 1);
                    argv[argv.length - 1] = "--optional-shaders";
                }
                break;
            }
            default:
                return "unknown step " + s;
        }
        File logs = new File(od, "logs");
        logs.mkdirs();
        File log = new File(logs, s + ".log");
        String head = "== " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(new Date()) + " " + Prefs.buildTag(this) + ", engine " + BuildConfig.NX_PACK_ENGINE + ": "
                + tool + " " + (selected == null ? String.join(" ", argv)
                        : String.join(" ", java.util.Arrays.copyOf(argv, argv.length - selected.size())) + " <" + selected.size() + " keys of " + keysFrom + ">") + "\n";
        Files.write(log.toPath(), head.getBytes(StandardCharsets.UTF_8), java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        if (otherVersionsNote != null) Files.write(log.toPath(), ("shaders: " + otherVersionsNote + "\n").getBytes(StandardCharsets.UTF_8), java.nio.file.StandardOpenOption.APPEND);
        if (s.equals("shaders")) {   // a failed shader's kept result would fail every Retry the same way: those shaders are translated again (ShaderResults)
            List<ShaderResults.Failed> again = ShaderResults.dropFailed(xlate);
            StringBuilder b = new StringBuilder();
            for (ShaderResults.Failed f : again) b.append("[retry] translating again, it failed before: ").append(f).append('\n');
            if (b.length() > 0) Files.write(log.toPath(), b.toString().getBytes(StandardCharsets.UTF_8), java.nio.file.StandardOpenOption.APPEND);
        }
        int cores = Runtime.getRuntime().availableProcessors();
        int workers = PackPolicy.workers(cores - 2, thermal);   // heat: one worker, never a pause (PackPolicy)
        PackEngine.setenv("DM_GAME", j.titleId());
        PackEngine.setenv("DM_REWRITE_J", String.valueOf(PackPolicy.workers(Math.min(4, cores), thermal)));   // native scan threads, one on a hot start
        PackEngine.setenv("NX_PACK_JOBS", String.valueOf(workers));
        PackEngine.setenv("J", s.equals("split") ? "1" : String.valueOf(workers));   // the split's J is its process pool: 1 = in this process
        PackEngine.setenv("DM_SPLIT_RESUME", splitScan.getPath());   // the split's kept scan results (only shader_split.py reads it)
        // the dump the split's RomFS is of: a program n > 0 (a Switch 2 Edition's program 1) keeps its shaders in its application's add-ons, which the split then
        // reads too, as pack_android.py does (scripts/pack_dump.py split_addons; BananaNative issue #356: only the base's RomFS was read)
        PackEngine.setenv("DM_SPLIT_DUMP", s.equals("split") ? dump.getPath() : "");
        // a profile with a selected set: the split keeps the code of only those shaders (and their pixel shaders), as the shaders step builds only them; a full
        // package of Pokopia held 4.3 GB and its scan ran out of memory (docs/reference/memory.md, A shader split that keeps every shader's code in memory)
        PackEngine.setenv("DM_SPLIT_SELECTED", s.equals("split") && selection(j) != null ? "1" : "0");
        // Try anyway: the split publishes without the files and parts it could not read (shader_split.py DM_SPLIT_INCOMPLETE), as a copy of Pokémon Legends: Z-A
        // with 72 MB of zeros over its French text needs; without it such a split stops (PrepareText.toolStopped offers Try anyway)
        PackEngine.setenv("DM_SPLIT_INCOMPLETE", s.equals("split") && j.tryAnyway() ? "1" : "0");
        // the split reads only the files the profile's shader_map.tsv names when the dump's build is the profile's, and keeps that result only when its tables are the
        // profile's; otherwise it scans every file (android/SHADERS.md, Targeted split)
        PackEngine.setenv("DM_SPLIT_TARGETED", "1");
        PackEngine.setenv("DM_OODLE_OOZ_LIB", "libunoodle.so");
        PackEngine.setenv("DM_OODLE_STATS", "");
        PackEngine.setenv("DM_PACKER_COMMIT", BuildConfig.NX_COMMIT);   // pack.tsv's packer: no repository on the phone to ask
        PackEngine.setenv("NX_PACK_WORK", od.getPath());
        PackEngine.setenv("NX_PACK_VERSION", v);
        PackEngine.setenv("TMPDIR", getCacheDir().getPath());
        // A .nup used where it is (PickedNup): the tools read its stand-in path through a descriptor this process holds (dm/tools/nup.py, DM_NUP_FD=<fd>:<path>);
        // empty for any other dump
        String nupFd = "";
        if (Nup.picked(dump)) {
            try {
                nupFd = nupFd(dump) + ":" + dump.getAbsolutePath();
            } catch (IOException e) {   // moved, deleted, or its permission taken back: the user picks it again (its card), then Retry
                failure = new PrepareText.Failure(e.getMessage(), "", PrepareText.FIX_RETRY);
                return e.getMessage();
            }
        }
        PackEngine.setenv("DM_NUP_FD", nupFd);
        // vk_android_build.py: the per-shader results (kept until the job is done: a rerun resumes from them), the translator and SPIRV-Tools from the APK's lib/
        // (bare names: the linker finds them in the APK, as System.loadLibrary does; ctypes loads them in this process)
        PackEngine.setenv("DMSH_VK_RESULTS", xlate.getPath());
        // the delta update: entries of the pack's older libraries that the profile's manifest has unchanged are kept, only the rest translated (android/SHADERS.md#delta-updates)
        // and the library the run-time shader layer built for the game (<pack>/shaders/layer/lib/v-<V>, LayerService): its entries are taken only at the manifest's hash like any
        // older library's, so a full-build entry the layer holds is kept and any other (a vertex entry padded for a request-only pair differs) is translated; no manifest row, no reuse
        PackEngine.setenv("DMSH_VK_DELTA_FROM", new File(pack, "shaders").getPath() + File.pathSeparator + new File(pack, "shaders/layer/lib").getPath());
        PackEngine.setenv("XLATE", "libdmsh_xlate.so");
        PackEngine.setenv("SPIRV_VAL", "libSPIRV-Tools-shared.so");
        // a library without every shader is a failed step, never a finished one; with Try anyway (the player's choice, warned that parts may not show) it is written
        PackEngine.setenv("DMSH_VK_REQUIRE_ALL", j.tryAnyway() || lacksOptional ? "0" : "1");
        // Re-evaluate at each shader step, including Resume. Limit the thread pool too:
        // one interpreter can otherwise fan out to all the threads in J.
        if (s.equals("shaders")) {
            int shaderWorkers = Prefs.shaderWorkerLimit(this, Prefs.shaderWorkers(this));
            PackEngine.setenv("J", String.valueOf(shaderWorkers));
            PackEngine.setenv("DMSH_VK_PROCS", String.valueOf(shaderWorkers));
            PackEngine.setenv("DMSH_VK_XLATE_J", String.valueOf((shaderWorkers + 1) / 2));
        }
        // Tests: ondevice/env.txt, KEY=VALUE lines, overrides any of the above for the tools (e.g. DMSH_VK_XLATE_J=6 to compare the translator's threads)
        File envFile = new File(od, "env.txt");
        int requestedSplitWorkers = 4;   // env.txt DM_SPLIT_WORKERS=1..4 caps the split's decode threads; DM_PREPARE_REUSE=0 builds without the Prepare cache (test comparisons)
        String prepareReuse = "1";
        String capturePath = null;
        if (envFile.isFile()) for (String l : Files.readAllLines(envFile.toPath(), StandardCharsets.UTF_8)) {
            int eq = l.indexOf('=');
            if (eq > 0 && !l.startsWith("#")) {
                String key = l.substring(0, eq).trim(), value = l.substring(eq + 1).trim();
                if (key.equals("DM_GLSLC_CAPTURE")) capturePath = value;
                else if (key.equals("DM_SPLIT_WORKERS")) requestedSplitWorkers = Integer.parseInt(value);
                else if (key.equals("DM_PREPARE_REUSE")) prepareReuse = value;
                else PackEngine.setenv(key, value);
                Files.write(log.toPath(), ("[env.txt] " + l.trim() + "\n").getBytes(StandardCharsets.UTF_8), java.nio.file.StandardOpenOption.APPEND);
            }
        }
        if (s.equals("split") && capturePath == null && !engine.simulated()) {
            try {
                List<String> captures = prepareGlslc(j, upRomfs);
                if (captures != null) {
                    List<String> args = new ArrayList<>(java.util.Arrays.asList(argv));
                    args.add("");   // optional DLC roots precede the capture files
                    args.addAll(captures);
                    argv = args.toArray(new String[0]);
                }
            } catch (InterruptedException e) { return "interrupted"; }
            catch (IOException e) { return e.getMessage(); }
        }
        PackEngine.setenv("DM_GAMES_DIR", generated ? profile.gamesDir.getPath() : "");
        PackEngine.setenv("DM_GAMES_FIRST", generated ? "1" : "");
        if (generated) {
            PackEngine.setenv("DM_GAME", j.titleId());
            PackEngine.setenv("DM_SPLIT_TARGETED", "0");
            PackEngine.setenv("DM_SPLIT_SELECTED", "0");
            PackEngine.setenv("DMSH_VK_REQUIRE_ALL", "1");
            // Previously prepared builds of this title can supply individual entries.
            // The builder checks the game, the full dependency proof and the entry hash.
            StringBuilder roots = new StringBuilder(new File(pack, "shaders").getPath());
            File parent = pack.getParentFile();
            File[] builds = parent == null ? null : parent.listFiles(f -> f.isDirectory()
                    && !f.equals(pack) && f.getName().startsWith(j.titleId() + "-"));
            if (builds != null) for (File other : builds)
                roots.append(File.pathSeparator).append(new File(other, "shaders").getPath());
            PackEngine.setenv("DMSH_VK_DELTA_FROM", roots.toString());
        }
        if (!j.codeOnly() && !engine.simulated()) {
            File cache = new File(new File(getCacheDir(), "prepare"), splitScan.getName());
            if (prepareReuse.equals("1") && (s.equals("split") || s.equals("shaders"))) {
                try {   // a new version of a generated game: only the shaders that changed are done again
                    String seeded = ShaderResults.seed(cache, j.titleId(), s);
                    if (seeded != null) Log.i(TAG, "prepare: " + seeded);
                } catch (IOException e) {
                    Log.w(TAG, "prepare: the " + s + " cache does not start from another build's: " + e);
                }
            }
            if (s.equals("split")) {
                int count = 1;
                if (requestedSplitWorkers > 1) {
                    ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
                    getSystemService(ActivityManager.class).getMemoryInfo(memory);
                    // Leave room for the serial archive reader and Android's low-memory reserve.
                    long headroom = memory.availMem - memory.threshold - (2L << 30);
                    if (!memory.lowMemory && headroom > 0)
                        count = Math.min(Math.min(workers, Math.min(4, requestedSplitWorkers)), 1 + (int) (headroom / (512L << 20)));
                }
                if (count > 1 || prepareReuse.equals("1")) {
                    argv = prepend(argv, String.valueOf(count), prepareReuse.equals("1") ? new File(cache, "split").getPath() : "", new File(tool).getName());
                    tool = "dm/gfx/tools/prepare_split.py";
                }
            } else if (s.equals("shaders")) {
                File index = new File(getNoBackupFilesDir(), "shader-index/" + j.titleId() + "/" + splitScan.getName() + ".tsv");
                PackEngine.setenv("DMSH_VK_PREPARE_INDEX", index.getPath());
                argv = prepend(argv, prepareReuse.equals("1") ? new File(cache, "shaders").getPath() : "", getApplicationInfo().sourceDir);
                tool = "dm/gfx/tools/prepare_shaders.py";
            } else if (s.equals("rewrite")) {
                argv = prepend(argv, "--prepare-reuse", prepareReuse);
            }
        }
        if (s.equals("shaders")) j.shadersMissing(0, 0);   // the step's own count (Tail), not an earlier run's
        Tail tail = new Tail(j, s, log);
        int code;
        tail.start();
        inTool = true;
        try {
            if (s.equals("split") && !engine.simulated()) {
                String socket = "nxoodle." + java.util.UUID.randomUUID();
                decoderSession = () -> new OodleService.Session(this, j.titleId(), pack, profileDir, socket);
                PackEngine.setenv("J", "1");   // one Python worker owns the decoder session and stream
                PackEngine.setenv("DM_OODLE_SOCKET", socket);
            }
            if (autoReason != null || stopReason != null) return "interrupted";
            if (s.equals("split")) PackEngine.setenv("DM_GLSLC_CAPTURE", capturePath == null ? "" : capturePath);
            code = engine.run(tool, argv, log.getPath());
        } finally {
            OodleService.Session session = decoder;
            decoderSession = null;
            decoder = null;
            inTool = false;
            try {
                if (s.equals("split")) {
                    PackEngine.setenv("DM_GLSLC_CAPTURE", "");
                    PackEngine.setenv("DM_OODLE_SOCKET", "");
                }
            } finally {
                try { if (session != null) session.finish(); }
                finally { tail.finish(); }
            }
        }
        Log.i(TAG, s + ": exit " + code);
        if (code == PackEngine.INTERRUPTED) return "interrupted";
        if (i == Job.PACK && (code == STALE_CODE || code == STALE_SURVEY) && !retriedRewrite) {
            retriedRewrite = true;
            j.retryRewrite(code == STALE_SURVEY);
            save(j, true);
            return "interrupted";
        }
        if (code != 0) {
            String why = tail.reason();   // the last [RED] line, or a traceback's last line after it (PrepareText.StopReason)
            failure = PrepareText.toolStopped(Job.stepText(i), code, why, log.getPath());
            // a split that offers Try anyway (a damaged dump, files that did not read) keeps its scan: Try anyway publishes it and reads again only what did not read
            // (ScanCache keeps no unreadable result), not the whole game a second time (Yoshi and the Mysterious Book: 21 GB)
            if (generated && s.equals("split") && !splitSkipped(log).isEmpty() && !PrepareText.FIX_ANYWAY.equals(failure.fix)) Job.deleteTree(splitScan);
            return s + " stopped with code " + code + (why != null ? ": " + why.replaceFirst("^\\[RED\\] ", "") : "") + " (log: " + log + ")";
        }
        if (generated && s.equals("rewrite") && !new File(profileDir, "game.tsv").isFile())
            return Tx.s(R.string.prepare_imported_rewrite_profile_missing);
        if (s.equals("split")) {
            if (generated) {
                if (j.profile().shaderInputs.isEmpty()) return Tx.s(R.string.prepare_imported_incomplete_shader_scan);
            }
            Outputs.finish(split);   // every output synced, then the marker: a reboot after the step is recorded done cannot leave cut tables accepted in split/
            // the scan results go only once job.json records the split done (work()): a kill before that resumes from them instead of scanning everything again
        }
        if (generated && s.equals("pack")) {
            String problem = Pack.libraryProblem(pack, j.titleId());
            if (problem != null) return problem;
        }
        long t = j.stepTotal(i);
        j.stepProgress(s, t > 0 ? t : 1, t > 0 ? t : 1, "");
        return null;
    }

    /** The steps that finished in this run of the job (work()): a step whose outputs are already gone again is not run a third time */
    private final java.util.Set<String> ranNow = new java.util.HashSet<>();
    private static final int STALE_CODE = 3;   // pack_android.py StaleCode.exit_code
    private static final int STALE_SURVEY = 4;   // pack_android.py caught StaleSurvey
    private boolean retriedRewrite;

    private static String[] prepend(String[] args, String... prefix) {
        String[] result = java.util.Arrays.copyOf(prefix, prefix.length + args.length);
        System.arraycopy(args, 0, result, prefix.length, args.length);
        return result;
    }

    /** Capture during split, after rewrite but before this build necessarily has a published pack or library. */
    private List<String> prepareGlslc(Job j, String romfs) throws IOException, InterruptedException {
        File games = j.buildKey() == null ? new File(PackNative.repo(), "dm/games") : j.profile().gamesDir;
        File profile = new File(games, j.titleId()), map = new File(profile, "shader_map.tsv");
        if (!map.isFile()) return null;
        // Most maps only name files shipped with the game. Avoid reopening the dump in that case.
        try (java.util.stream.Stream<String> rows = Files.lines(map.toPath(), StandardCharsets.UTF_8)) {
            if (rows.noneMatch(row -> row.contains("/glslc_capture/"))) return null;
        }
        DumpLayout.Found found = DumpLayout.find(j.dump());
        if (found.error != null || !j.titleId().equals(found.titleId) || j.version() != found.version) return null;
        String build = Profile.buildKey(found.version, found.buildIds);
        if (build == null || j.buildKey() != null && !build.equals(j.buildKey())) return null;
        Set<String> expected = glslcFiles(map, found.build);
        if (expected.isEmpty()) return null;
        File title = new File(getNoBackupFilesDir(), "glslc/" + j.titleId());
        File captured = new File(new File(title, build), "glslc_capture");
        Set<String> missing = new java.util.HashSet<>(expected);
        missing.removeIf(name -> GpuPrepareService.validOutput(new File(captured, name), name));
        if (missing.isEmpty()) return capturePaths(captured, expected);
        File supplied = new File(DumpLayout.dir(j.dump(), found.version), "glslc_capture");
        if (missing.size() == expected.size() && missing.stream().allMatch(name -> GpuPrepareService.validOutput(new File(supplied, name), name)))
            return capturePaths(supplied, expected);
        if (supplied.isDirectory()) {
            Files.createDirectories(captured.toPath());
            File staging = new File(captured, ".import");
            try {
                for (java.util.Iterator<String> it = missing.iterator(); it.hasNext();) {
                    String name = it.next();
                    File source = new File(supplied, name);
                    if (!source.isFile()) continue;
                    try (FileOutputStream dst = new FileOutputStream(staging)) {
                        if (!GpuPrepareService.readOutput(source, name, dst)) continue;
                    }
                    Files.move(staging.toPath(), new File(captured, name).toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                    it.remove();
                }
            } finally { Files.deleteIfExists(staging.toPath()); }
            if (missing.isEmpty()) return capturePaths(captured, expected);
        }
        if (!importsGlslc(j.pack())) return null;

        // The profile gives load order. A previous pack.tsv may still name another version's modules.
        List<String> modules = new ArrayList<>(), builds = new ArrayList<>();
        File game = new File(profile, "game.tsv");
        for (String line : Files.readAllLines(game.toPath(), StandardCharsets.UTF_8)) if (line.startsWith("modules\t")) {
            for (String module : line.substring(8).trim().split("\\s+")) {
                String id = found.buildIds.get(module);
                if (id == null) continue;
                String stamp = id.substring(0, 32);
                File fixups = new File(j.pack(), module + ".fixups.tsv");
                if (!Files.readAllLines(fixups.toPath(), StandardCharsets.UTF_8).contains("# BUILD_ID\t" + stamp))
                    throw new IOException("Rewritten " + module + " differs from the dump selected for shader capture");
                modules.add(module);
                builds.add(module + "=" + stamp);
            }
            break;
        }
        if (!modules.contains("main")) throw new IOException("No main module for shader capture");
        Bundle request = new Bundle();
        File log = new File(new File(j.dir(), "logs"), "glslc.log");
        request.putString("log", log.getPath());
        request.putString("title", j.titleId());
        request.putString("pack", j.pack().getPath());
        request.putString("profile", game.getPath());
        request.putString("modules", String.join(" ", modules));
        request.putString("build", "v" + found.version + "\t" + String.join("\t", builds));
        request.putString("romfs", romfs);
        request.putString("capture", captured.getPath());
        File scratch = new File(getCacheDir(), "glslc-boot");
        request.putString("scratch", scratch.getPath());
        File scope = GpuCacheLease.scope(getNoBackupFilesDir(), j.titleId(), j.buildKey());
        java.util.function.BooleanSupplier cancelled = () -> stopReason != null || autoReason != null || gameNeedsGpu(j, scope);
        if (cancelled.getAsBoolean()) { main.post(this::policy); throw new InterruptedException(); }
        Files.createDirectories(captured.toPath());
        stepLog(j, "Booting to capture run-time shaders; log: " + log);
        GpuPrepareService.CaptureWatch watch = new GpuPrepareService.CaptureWatch(captured, missing, SystemClock.elapsedRealtime());
        GpuPrepareService.Result result = GpuPrepareService.run(this, request, cancelled, () -> watch.poll(SystemClock.elapsedRealtime()));
        stepLog(j, result.message);
        if (result.cancelled) { main.post(this::policy); throw new InterruptedException(); }
        if (result.complete) return capturePaths(captured, expected);
        if (j.tryAnyway()) return null;
        throw new IOException(result.message + " (capture log: " + log + ")");
    }

    private static List<String> capturePaths(File dir, Set<String> names) {
        List<String> paths = new ArrayList<>();
        for (String name : new java.util.TreeSet<>(names)) paths.add(new File(dir, name).getPath());
        return paths;
    }

    private static boolean importsGlslc(File pack) throws IOException {
        if (importsCompiler(new File(pack, "main.patched.bin"))) return true;
        File nros = new File(pack, "nro.tsv");
        if (nros.isFile()) for (String row : Files.readAllLines(nros.toPath(), StandardCharsets.UTF_8)) {
            String module = row.split("\t", 2)[0];
            if (module.matches("nro[0-9]+") && importsCompiler(new File(pack, module + ".patched.bin"))) return true;
        }
        return false;
    }

    /** Patched images retain MOD0 and the ELF64 dynamic symbol table. Only an undefined symbol is an import. */
    private static boolean importsCompiler(File image) throws IOException {
        byte[] name = "glslcCompile\0".getBytes(StandardCharsets.US_ASCII);
        try (FileChannel f = FileChannel.open(image.toPath())) {
            ByteBuffer b = f.map(FileChannel.MapMode.READ_ONLY, 0, f.size()).order(ByteOrder.LITTLE_ENDIAN);
            int mod = b.getInt(4);
            if (b.getInt(mod) != 0x30444f4d) return false;   // MOD0
            int dyn = Math.addExact(mod, b.getInt(mod + 4));
            int symbols = 0, strings = 0, hash = 0;
            for (int p = dyn; b.getLong(p) != 0; p = Math.addExact(p, 16)) {
                long tag = b.getLong(p);
                if (tag == 4) hash = Math.toIntExact(b.getLong(p + 8));       // DT_HASH
                if (tag == 5) strings = Math.toIntExact(b.getLong(p + 8));    // DT_STRTAB
                if (tag == 6) symbols = Math.toIntExact(b.getLong(p + 8));    // DT_SYMTAB
            }
            if (symbols <= 0 || strings <= 0 || strings > b.limit()) return false;
            int n = hash == 0 ? (strings - symbols) / 24 : b.getInt(hash + 4);
            if (n < 0 || n > (b.limit() - symbols) / 24) throw new IOException("Invalid symbol count in " + image);
            for (int i = 1; i < n; i++) {
                int sym = symbols + i * 24;
                if (b.getShort(sym + 6) != 0) continue;
                int offset = b.getInt(sym);
                if (offset < 0 || offset > b.limit() - strings - name.length) continue;
                int pos = strings + offset, k = 0;
                while (k < name.length && b.get(pos + k) == name[k]) k++;
                if (k == name.length) return true;
            }
            return false;
        } catch (ArithmeticException | IndexOutOfBoundsException e) {
            throw new IOException("Invalid dynamic tables in " + image, e);
        }
    }

    /** One compiler output can supply several shader keys. Splitter source paths name the whole output by hash. */
    static java.util.Set<String> glslcFiles(File map, long version) throws IOException {
        java.util.Set<String> files = new java.util.HashSet<>();
        Pattern source = Pattern.compile("(?:/v" + version + ")?/glslc_capture/([0-9a-f]{16}\\.glslc)#.*");
        try (java.io.BufferedReader rows = Files.newBufferedReader(map.toPath(), StandardCharsets.UTF_8)) {
            for (String line; (line = rows.readLine()) != null;) {
                if (!line.contains("/glslc_capture/")) continue;
                String[] row = line.split("\\t", 6);
                if (row.length < 5 || !row[0].endsWith(".bin")) continue;
                Matcher m = source.matcher(row[4]);
                if (m.matches()) files.add(m.group(1));
            }
        }
        return files;
    }

    /** Job.dropMissing with a line in the step's log for each step that runs again; → those steps */
    private List<String> dropMissing(Job j, String when) {
        File cache = j.shaderCache();   // before the check: a library the pack held that went is no longer the job's
        List<String> gone = j.dropMissing();
        if (!gone.isEmpty()) {
            stepLog(j, "outputs missing " + when + ": " + String.join(", ", gone) + " recorded done, but "
                    + (gone.contains("rewrite") ? "the pack folder " + j.pack() + " has no complete " + String.join(", ", j.codeModules()) + " (patched.bin and its key)" : "")
                    + (gone.contains("rewrite") && gone.contains("shaders") ? " and " : "")
                    + (gone.contains("shaders") ? "no shader library v-" + BuildConfig.NX_DMSH_VK_CHAIN + " in " + cache : "")
                    + ": running " + (gone.size() == 1 ? "it" : "them") + " again (finished shader results are kept)");
            save(j, true);
        }
        return gone;
    }

    /** The profile's selected shader keys (ShaderLibs.selection), null when it has no selected set (or the engine is simulated: no repository) */
    private List<String> selection(Job j) throws IOException {
        if (engine.simulated() || j.buildKey() != null) return null;
        return ShaderLibs.selection(new File(PackNative.repo(), "dm/games/" + j.titleId()));
    }

    /**
     * null when the split found the shaders the app's profile lists (the rows of its shader_map.tsv, as a Mac split of the same dump writes them), else what to do.
     * vk_android_build.py builds the keys of the profile's map from the split's package: another map means a dump with other shaders (modified, or incomplete).
     */
    private String splitMatchesProfile(Job j, File split) {
        if (engine.simulated()) return null;
        File have = new File(split, "shader_map.tsv");
        try {
            File want = j.buildKey() == null ? new File(PackNative.repo(), "dm/games/" + j.titleId() + "/shader_map.tsv")
                    : new File(new File(j.profile().gamesDir, j.titleId()), "shader_map.tsv");
            if (ShaderLibs.sameMap(want, have)) return null;   // row by row: the comment lines are the split tool's wording, which changed (ShaderLibs.tableRows)
            if (ShaderLibs.absentOptional(want.getParentFile(), have, j.version()) != null) return null;   // a registered build that lacks only the profile's optional shaders, or only what another listed version of the game has (the shaders step leaves them out)
        } catch (IOException | RuntimeException | UnsatisfiedLinkError e) {
            // the app's own list is missing (work() refuses a game this APK does not include, so this is an app built without the profile's tables) or the split's
            String why = "cannot compare the dump's shaders with the app's list: " + e.getMessage();
            failure = new PrepareText.Failure("The app could not compare your dump's shaders with its list for " + j.name() + ". Tap Retry. If it stops again, Details has the error.",
                    why, PrepareText.FIX_RETRY);
            return why;
        }
        try {
            Outputs.delete(split);   // a Retry splits again, from the start
        } catch (IOException e) {
            Log.w(TAG, "split: " + e.getMessage());   // its step is pending: the next run's Outputs.begin tries again
        }
        Job.deleteTree(j.splitScan(this));
        j.stepState("split", "pending");
        // a file the split could not read is not the dump's fault when the phone ran out of memory reading it: say what happened (its "unreadable:" lines)
        List<String> skipped = splitSkipped(new File(new File(j.dir(), "logs"), "split.log"));
        String mem = null;
        for (String w : skipped) if (w.contains("MemoryError")) { mem = w; break; }
        String log = "Log: " + new File(new File(j.dir(), "logs"), "split.log");
        if (mem != null) {
            failure = new PrepareText.Failure("The phone ran out of memory while finding the shaders. Close other apps, then tap Retry.", "Left out: " + mem + "\n" + log, PrepareText.FIX_RETRY);
            return "the phone ran out of memory while finding the shaders in " + mem.replaceFirst(":.*", "") + " (its shaders were left out). Close other apps, then Retry";
        }
        if (!skipped.isEmpty()) {
            // Try anyway splits again and takes the result without the profile's check (splitMatchesProfile), the files that did not read left out
            failure = new PrepareText.Failure("The app could not read " + skipped.size() + (skipped.size() == 1 ? " file" : " files") + " of your dump. The file may be damaged: "
                    + "copy or dump the game again and tap Retry, or Try anyway to prepare without them.", "Not read: " + String.join("\n", skipped) + "\n" + log, PrepareText.FIX_ANYWAY);
            return "the split could not read " + skipped.size() + (skipped.size() == 1 ? " file" : " files") + " of the dump (" + skipped.get(0)
                    + "), so its shaders are not the ones this app knows for " + j.name() + ". The file may be damaged: dump the game again, then Retry";
        }
        failure = PrepareText.shadersDiffer(j.name(), Profile.versionName(j.version()), "The split's " + have.getName() + " differs from the app's dm/games/" + j.titleId()
                + "/shader_map.tsv.\n" + log);
        return "the dump's shaders are not the ones this app knows for " + j.name() + " (" + Profile.versionName(j.version()) + ", " + have.getName()
                + " differs). The dump may be incomplete or modified: dump the game again, then Retry";
    }

    /** The files the last split left out and why: its "unreadable: <file>: <reason>" lines after the log's last "== " header (shader_split.py); empty when none or no log */
    static List<String> splitSkipped(File log) {
        List<String> out = new java.util.ArrayList<>();
        try {
            for (String l : Files.readAllLines(log.toPath(), StandardCharsets.UTF_8)) {
                if (l.startsWith("== ")) out.clear();
                else if (l.startsWith("unreadable: ")) out.add(l.substring(12).trim());
            }
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "split log: " + e);
        }
        return out;
    }

    /** Whether the split's package holds the code of every selected shader: a package written with DM_SPLIT_SELECTED lists its keys in pkg/selected.txt; a full one has none */
    static boolean splitHolds(File split, List<String> selected) {
        File f = new File(new File(split, "pkg"), "selected.txt");
        if (!f.isFile()) return true;
        if (selected == null) return false;
        try {
            java.util.Set<String> have = new java.util.HashSet<>(Files.readAllLines(f.toPath(), StandardCharsets.UTF_8));
            return have.containsAll(selected);
        } catch (IOException e) {
            return false;
        }
    }

    /** Reads the step's log as it grows: progress lines into the job, the reason for a failure's message (the last [RED] line, or a traceback's: PrepareText.StopReason) */
    private final class Tail extends Thread {
        private final Job j;
        private final String step;
        private final File log;
        private volatile boolean done;
        private long pos;
        private String rewriteModule;
        private final StringBuilder partial = new StringBuilder();
        private final PrepareText.StopReason stop = new PrepareText.StopReason();

        Tail(Job j, String step, File log) {
            super("nxpack-tail");
            this.j = j;
            this.step = step;
            this.log = log;
            pos = log.length();
        }

        @Override public void run() {
            while (!done) {
                if (!read()) SystemClock.sleep(300);
            }
            while (read()) { /* Drain the finished tool's log through its summary. */ }
        }

        void finish() {
            done = true;
            boolean interrupted = false;
            while (isAlive()) {
                try { join(); }
                catch (InterruptedException e) { interrupted = true; }
            }
            if (interrupted) Thread.currentThread().interrupt();
        }

        /** True when another chunk was already available. */
        private boolean read() {
            boolean more;
            try (RandomAccessFile f = new RandomAccessFile(log, "r")) {
                long len = f.length();
                if (len <= pos) return false;
                f.seek(pos);
                byte[] b = new byte[(int) Math.min(len - pos, 1 << 20)];
                f.readFully(b);
                pos += b.length;
                more = pos < len;
                partial.append(new String(b, StandardCharsets.UTF_8));
            } catch (IOException e) {
                return false;
            }
            int start = 0, nl;
            boolean changed = false;
            boolean rewriteProgress = false;
            while ((nl = partial.indexOf("\n", start)) >= 0) {
                String line = partial.substring(start, nl).trim();
                start = nl + 1;
                PrepareProgress.Line progress = PrepareProgress.parse(line);
                Matcher st = STAGE.matcher(line);
                if (progress != null) {
                    j.stepProgress(step, progress);
                    rewriteProgress |= rewriteModule != null && progress.kind.equals("code");
                    changed = true;
                } else if (st.find()) {
                    String text = st.group(1).trim();
                    if (step.equals("rewrite")) {
                        rewriteModule = PrepareProgress.module(text);
                        rewriteProgress = false;
                    }
                    j.stepNote(step, text);
                    changed = true;
                } else if (stop.line(line)) {
                    long[] miss = PrepareText.missingShaders(line);   // Try anyway: shaders this game version lacks, said once the game is ready (Ondevice.addGame)
                    if (miss != null && j.tryAnyway()) { j.shadersMissing(miss[0], miss[1]); changed = true; }   // not for an optional shader the profile names: that is no warning
                }
            }
            partial.delete(0, start);
            if (rewriteProgress) readRewritePhase();
            if (changed) save(j, false);
            return more;
        }

        /** The packer forwards a weighted count and keeps the phase in the module log.
         * Read only after a count for this module, when its log has been opened for this attempt. */
        private void readRewritePhase() {
            File moduleLog = new File(j.pack(), "rewrite_" + rewriteModule + ".log");
            try (RandomAccessFile f = new RandomAccessFile(moduleLog, "r")) {
                long length = f.length();
                byte[] end = new byte[(int) Math.min(length, 16_384)];
                f.seek(length - end.length);
                f.readFully(end);
                String phase = PrepareProgress.rewritePhase(new String(end, StandardCharsets.UTF_8));
                if (!phase.isEmpty()) j.rewritePhase(phase);
            } catch (IOException ignored) { /* The packer can reopen the log to repeat a module. */ }
        }

        /** Why the step stopped, read once the tool is done (finish): null when its log gave no reason */
        String reason() { return stop.reason; }
    }

    // ---- State out: job.json, the notification, the launcher ----

    /** Writes job.json (at most every 2 s unless forced) and tells the notification and the launcher */
    private void save(Job j, boolean force) {
        long now = SystemClock.elapsedRealtime();
        synchronized (this) {
            if (force || now - lastSave >= 2000) {
                lastSave = now;
                try {
                    j.save();
                } catch (IOException e) {
                    Log.e(TAG, "job.json: " + e);
                }
            }
        }
        main.post(() -> publish(j, force));
    }

    private void publish(Job j, boolean force) {
        if (j == null || worker != null && j != job) return;
        long now = SystemClock.elapsedRealtime();
        if (force || now - lastSend >= 250) {
            lastSend = now;
            Message m = Message.obtain(null, MSG_STATE);
            Bundle b = new Bundle();
            b.putString("job", j.json());
            b.putString("file", j.file.getPath());
            b.putBoolean("alive", worker != null);
            m.setData(b);
            for (Messenger c : clients) {
                try {
                    c.send(Message.obtain(m));
                } catch (RemoteException e) {
                    clients.remove(c);
                }
            }
        }
        if (worker != null && (force || now - lastNote >= 1000)) {
            lastNote = now;
            nm.notify(NOTE, note(j));
        }
    }

    private boolean handle(Message m) {
        switch (m.what) {
            case MSG_REGISTER:
                if (m.replyTo != null) {
                    clients.add(m.replyTo);
                    if (job != null) publish(job, true);
                }
                return true;
            case MSG_UNREGISTER:
                clients.remove(m.replyTo);
                return true;
            default:
                return false;
        }
    }

    private Notification note(Job j) {
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        Notification.Builder b = new Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_banana_mono).setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_PROGRESS).setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                .setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        String name = j == null ? Tx.s(R.string.prepare_a_game) : j.name();
        String sim = engine.simulated() ? Tx.s(R.string.prepare_simulated) : "";
        if (j == null) return b.setContentTitle(Tx.s(R.string.prepare_preparing_name, name) + sim).setContentText(Tx.s(R.string.prepare_starting)).build();
        String state = j.state();
        int pct = (int) Math.round(j.overall() * 100);
        int i = j.current();
        if (state.equals("done")) return b.setContentTitle(Tx.s(R.string.prepare_name_is_ready_title, name) + sim).setContentText(Tx.s(R.string.prepare_open_and_tap_play)).setAutoCancel(true).build();
        boolean running = state.equals("running") && worker != null;
        boolean waiting = state.equals("paused") && worker != null;   // the policy's pause: it goes on by itself
        b.setContentTitle(Tx.s(running ? R.string.prepare_preparing_name : waiting ? R.string.prepare_waiting_name : state.equals("failed") ? R.string.prepare_could_not_prepare_name : R.string.prepare_paused_name, name) + sim);
        Intent pause = new Intent(this, PackService.class).setAction(ACTION_PAUSE).putExtra(EXTRA_FROM, "notification").putExtra(EXTRA_JOB, j.file.getPath());
        Notification.Action pauseAction = new Notification.Action.Builder(null, Tx.s(R.string.prepare_pause),
                PendingIntent.getService(this, 1, pause, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)).build();
        if (waiting) {
            String why = Job.reasonText(j.reason()) + (j.reasonDetail().isEmpty() ? "" : "\n" + j.reasonDetail());
            b.setContentText(Job.reasonText(j.reason())).setStyle(new Notification.BigTextStyle().bigText(j.stepText() + " · " + pct + " %\n" + why))
                    .setSubText(Tx.s(R.string.prepare_step_n_of_m_pct, i + 1, Job.STEPS.length, pct)).setOngoing(true).addAction(pauseAction);
            if (j.canGoOn()) {
                Intent goOn = new Intent(this, PackService.class).setAction(ACTION_GO_ON).putExtra(EXTRA_FROM, "notification");
                b.addAction(new Notification.Action.Builder(null, Tx.s(R.string.prepare_go_on_anyway),
                        PendingIntent.getService(this, 3, goOn, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)).build());
            }
            return b.build();
        }
        if (running) {
            long d = j.stepDone(i), t = j.stepTotal(i);
            if (t > Integer.MAX_VALUE) b.setProgress(1000, (int) Math.round(1000.0 * Math.min(d, t) / t), false);
            else if (t > 1) b.setProgress((int) t, (int) Math.min(d, t), false);
            else b.setProgress(100, pct, false);
            String eta = Job.etaText(j.shadersEta());
            b.setContentText(j.stepText() + (eta.isEmpty() ? "" : " · " + eta) + j.quietText())
                    .setSubText(Tx.s(R.string.prepare_step_n_of_m_pct, i + 1, Job.STEPS.length, pct)).setOngoing(true).addAction(pauseAction);
        } else {
            String why = state.equals("failed") ? j.error() : Job.reasonText(j.reason());
            b.setContentText(j.stepText() + " · " + pct + " %").setStyle(new Notification.BigTextStyle().bigText(j.stepText() + " · " + pct + " %\n" + why)).setOngoing(false);
            Intent resume = new Intent(this, PackService.class).setAction(ACTION_START).putExtra(EXTRA_JOB, j.file.getPath());
            b.addAction(new Notification.Action.Builder(null, Tx.s(state.equals("failed") ? R.string.prepare_retry : R.string.prepare_resume),
                    PendingIntent.getForegroundService(this, 2, resume, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)).build());
        }
        return b.build();
    }
}
