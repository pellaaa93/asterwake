package dev.nxnative.android;

import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.*;
import java.io.File;
import java.io.DataInputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** One import's GPU compiler or shader capture boot. Unbinding ends all its native threads. */
public final class GpuPrepareService extends Service {
    private boolean started;
    private IBinder captureOwner;
    private SaveStore.Lock cacheLock;
    private final Messenger endpoint = new Messenger(new Handler(Looper.getMainLooper(), message -> {
        if (message.what == STOP) {
            exit();
            return true;
        }
        if (started || message.replyTo == null) return true;
        started = true;
        Bundle request = message.getData();
        Messenger reply = message.replyTo;
        boolean capture = request.getString("capture") != null;
        if (capture) {
            captureOwner = reply.getBinder();
            try { captureOwner.linkToDeath(GpuPrepareService::exit, 0); }
            catch (RemoteException e) { exit(); return true; }
        }
        new Thread(() -> {
            String result, outcome = "failed";
            try {
                String title = request.getString("title");
                if (capture) {
                    startCapture(request, title);
                    return;   // The host runs on its own thread until the client stops this process.
                }
                Pack pack = Pack.read(new File(request.getString("pack")));
                if (!title.equals(pack.titleId)) throw new IOException("the pack title differs from the import job");
                Native.load(title);
                String key = Native.configure(pack);
                File temp = GpuCacheLease.cacheDirectory(getExternalFilesDir(null), title, key);
                if (!temp.isDirectory() && !temp.mkdirs()) throw new IOException("cannot create GPU cache folder");
                cacheLock = GpuCacheLease.tryCompiler(GpuCacheLease.scope(getNoBackupFilesDir(), title, key));
                if (cacheLock == null) {
                    outcome = "busy";
                    throw new IOException("this build's GPU cache is in use");
                }
                File library = ShaderLibs.hostLibrary(pack.dir, title, BuildConfig.NX_DMSH_VK_CHAIN,
                        BuildConfig.NX_DMSH_VK_ABI, BuildConfig.NX_DMSH_VK_ABI_COMPAT);
                if (library == null) throw new IOException("no validated shader library");
                File log = new File(request.getString("log"));
                if (Native.openLog(log.getPath()) != 0) throw new IOException("cannot open GPU preparation log");
                List<String> env = new ArrayList<>();
                ThorProfile.ensureDriver(this, title);
                GpuDriver.env(this, title, env);
                env.add("DM_TEMP=" + temp);
                env.add("DM_VK_IMPORT_PROGRESS=" + ComputeProgress.file(this, temp, title));
                env.add("DM_VK_SHLIB=" + library);
                env.add("DM_VK_PREWARM=0");
                env.add("DM_VK_PSO_ASYNC=0");
                env.add("DM_VK_CS_ASYNC=0");
                env.add("DM_VK_LAYER=0");
                if (Prefs.fp16(this, title)) { env.add("TU_DEBUG=fp16"); env.add("FD_MESA_DEBUG=fp16"); }
                Native.selftestEnv(env.toArray(new String[0]));
                int rc = Native.prepareCompute();
                outcome = rc == 0 ? "complete" : rc == 1 ? "again" : "failed";   // (1: over the memory or map limit)
                result = "GPU import preparation returned " + rc + "; graphics pipelines require recorded draw state; log: " + log;
            } catch (Exception | LinkageError e) {
                result = (capture ? "Shader capture unavailable: " : "GPU import preparation unavailable: ") + e.getMessage();
            }
            try {
                Message done = Message.obtain(null, 1);
                Bundle data = new Bundle(); data.putString("result", result); data.putString("outcome", outcome); done.setData(data);
                reply.send(done);
            } catch (RemoteException ignored) { /* the importing process ended */ }
        }, "nx-gpu-import").start();
        return true;
    }));

    private static void exit() { android.os.Process.killProcess(android.os.Process.myPid()); }

    private void startCapture(Bundle request, String title) throws IOException {
        Native.load(title);
        List<String> args = new ArrayList<>(List.of("nxhost", request.getString("pack")));
        String modules = request.getString("modules");
        if ("generic".equals(Native.host())) {
            String error = Native.configureGeneric(request.getString("profile"), title, modules, request.getString("build"));
            if (error != null) throw new IOException(error);
        } else args.addAll(List.of(modules.split(" ")));
        String romfs = request.getString("romfs");
        Nup.Ref ref = Nup.parse(romfs);
        if (ref != null && PickedNup.is(this, ref.path)) {
            File source = new File(ref.path);
            romfs = PickedPath.forHost(romfs, source, PickedNup.detachedFd(this, source));
        }
        File scratch = new File(request.getString("scratch"));
        // A new worker in this dedicated process is the first possible writer since its predecessor died.
        reapCaptureTemps(new File(request.getString("capture")));
        Job.deleteTree(scratch);
        Files.createDirectory(scratch.toPath());
        List<String> env = new ArrayList<>(List.of("DM_ROMFS=" + romfs, "DM_ROOT=" + scratch, "HOME=" + scratch,
                "DM_SAVE=" + Files.createDirectory(new File(scratch, "save").toPath()),
                "DM_TEMP=" + Files.createDirectory(new File(scratch, "temp").toPath()), "TMPDIR=" + scratch,
                "DM_GLSLC_CAPTURE=" + request.getString("capture"), "DM_AUDIO=0", "DM_VK_LAYER=0", "DM_VK_PREWARM=0"));
        GpuDriver.env(this, title, env);
        int rc = Native.start(args.toArray(new String[0]), env.toArray(new String[0]), request.getString("log"), scratch.getPath());
        if (rc != 0) throw new IOException("the capture host did not start (" + rc + ")");
    }

    /** Only atomically published compiler outputs count as activity. */
    static final class CaptureWatch {
        static final long MAX_MS = 120_000, IDLE_MS = 45_000;
        final File directory;
        final Set<String> expected;
        final long start;
        long lastOutput;
        final Set<String> seen = new java.util.HashSet<>();

        CaptureWatch(File directory, Set<String> expected, long now) {
            this.directory = directory;
            this.expected = expected;
            start = lastOutput = now;
            String[] existing = outputs();
            if (existing != null) for (String name : existing) if (!expected.contains(name)) seen.add(name);
        }

        private String[] outputs() {
            return directory.list((d, n) -> n.endsWith(".glslc") && new File(d, n).isFile());
        }

        Result poll(long now) {
            String[] names = outputs();
            if (names == null) return new Result("Cannot read shader capture folder", "failed");
            for (String name : names) {
                if (!seen.contains(name) && validOutput(new File(directory, name), name)) {
                    seen.add(name);
                    lastOutput = now;
                }
            }
            if (seen.containsAll(expected)) return new Result("Captured all " + expected.size() + " compiler outputs", "complete");
            String why;
            if (now - start >= MAX_MS) why = "time limit";
            else if (now - lastOutput >= IDLE_MS) why = "no new compiler output";
            else return null;
            long found = expected.stream().filter(seen::contains).count();
            return new Result("Shader capture stopped (" + why + "), found " + found + " of " + expected.size() + " required outputs", "failed");
        }
    }

    static boolean validOutput(File file, String name) {
        try { return readOutput(file, name, null); }
        catch (IOException e) { return false; }
    }

    /** When collecting from the dump, stage exactly the bytes validated for this name. */
    static boolean readOutput(File file, String name, java.io.OutputStream staged) throws IOException {
        long size = file.length();
        if (size < 0x48 || size > 64L << 20 || !file.isFile()) return false;
        try (DataInputStream in = new DataInputStream(new FileInputStream(file))) {
            byte[] buf = new byte[8192];
            in.readFully(buf, 0, 0x48);
            ByteBuffer header = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN);
            if (header.getInt(0) != 0x19866891 || header.getInt(0x44) != size) return false;
            long hash = 0xcbf29ce484222325L, remaining = size;
            int chunk = 0x48;
            while (true) {
                for (int i = 0; i < chunk; i++) hash = (hash ^ (buf[i] & 255)) * 0x100000001b3L;
                if (staged != null) staged.write(buf, 0, chunk);
                remaining -= chunk;
                if (remaining == 0) break;
                chunk = (int)Math.min(remaining, buf.length);
                in.readFully(buf, 0, chunk);
            }
            return in.read() == -1 && name.equals(String.format(java.util.Locale.ROOT, "%016x.glslc", hash));
        } catch (java.io.EOFException | java.io.FileNotFoundException e) { return false; }
    }

    static void reapCaptureTemps(File directory) throws IOException {
        try (java.nio.file.DirectoryStream<java.nio.file.Path> files = Files.newDirectoryStream(directory.toPath(), "*.glslc.??????")) {
            for (java.nio.file.Path path : files) {
                if (path.getFileName().toString().matches("[0-9a-f]{16}\\.glslc\\.[A-Za-z0-9]{6}") &&
                        Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                    Files.deleteIfExists(path);
            }
        }
    }

    @Override public IBinder onBind(Intent intent) { return endpoint.getBinder(); }
    @Override public boolean onUnbind(Intent intent) {
        // Keep the cache lease until every native worker has stopped with this process.
        exit();
        return false;
    }

    /** Called on PackService's worker. Cancellation unbinds and terminates only the compiler process. */
    static final int STOP = 2;
    private static final int STOP_GRACE_MS = 1000;

    private static int compilerPid(Context context) {
        android.app.ActivityManager am = context.getSystemService(android.app.ActivityManager.class);
        List<android.app.ActivityManager.RunningAppProcessInfo> processes = am.getRunningAppProcesses();
        String name = context.getPackageName() + ":gpu_prepare";
        if (processes != null) for (android.app.ActivityManager.RunningAppProcessInfo p : processes)
            if (p.uid == android.os.Process.myUid() && name.equals(p.processName)) return p.pid;
        return 0;
    }

    private static boolean awaitExit(CountDownLatch exited, boolean bounded) {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(STOP_GRACE_MS);
        boolean interrupted = false;
        try {
            for (;;) {
                try {
                    if (bounded) return exited.await(end - System.nanoTime(), TimeUnit.NANOSECONDS);
                    exited.await();
                    return true;
                } catch (InterruptedException e) { interrupted = true; }
            }
        } finally { if (interrupted) Thread.currentThread().interrupt(); }
    }

    static final class Result {
        final String message;
        final boolean cancelled, complete, again;   // again: the process ended, or stopped at its memory limit: a new one goes on
        Result(String message, String outcome) {
            this.message = message;
            cancelled = "cancelled".equals(outcome) || "busy".equals(outcome);
            complete = "complete".equals(outcome);
            again = "again".equals(outcome);
        }
    }

    static Result run(Context context, Job job, BooleanSupplier cancelled) throws InterruptedException {
        Bundle data = new Bundle(); data.putString("title", job.titleId());
        data.putString("pack", job.pack().getPath());
        File log = new File(new File(job.dir(), "logs"), "gpu.log");
        data.putString("log", log.getPath());
        Result result = run(context, data, cancelled, null);
        if (result.complete || result.cancelled) return result;
        return new Result(result.message + "\nGPU preparation log: " + log, result.again ? "again" : "failed");
    }

    static Result run(Context context, Bundle requestData, BooleanSupplier cancelled,
                      java.util.function.Supplier<Result> poll) throws InterruptedException {
        if (cancelled.getAsBoolean()) return new Result("GPU preparation cancelled", "cancelled");
        java.util.concurrent.atomic.AtomicBoolean closing = new java.util.concurrent.atomic.AtomicBoolean();
        CountDownLatch done = new CountDownLatch(1);
        CountDownLatch exited = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicReference<IBinder> remote = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicInteger capturePid = new java.util.concurrent.atomic.AtomicInteger();
        Result pending = new Result("GPU preparation ended without a reply", "failed");
        java.util.concurrent.atomic.AtomicReference<Result> result = new java.util.concurrent.atomic.AtomicReference<>(pending);
        // A compiler that exits can resume with the next shader. A binding failure never started a pass.
        java.util.function.Consumer<String> disconnect = reason -> {
            result.compareAndSet(pending, new Result(reason, remote.get() == null ? "failed" : "again"));
            done.countDown();
        };
        Messenger reply = new Messenger(new Handler(Looper.getMainLooper(), message -> {
            Bundle data = message.getData();
            result.set(new Result(data.getString("result"), data.getString("outcome")));
            done.countDown(); return true;
        }));
        ServiceConnection connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                if (closing.get() || done.getCount() == 0 || !remote.compareAndSet(null, binder)) return;
                IBinder.DeathRecipient death = () -> {
                    disconnect.accept("GPU preparation process exited before returning a result");
                    exited.countDown();
                };
                try { binder.linkToDeath(death, 0); }
                catch (RemoteException e) { death.binderDied(); return; }
                if (poll != null) {
                    capturePid.set(compilerPid(context));
                    boolean cancel = cancelled.getAsBoolean();
                    if (closing.get() || cancel || capturePid.get() <= 0) {
                        if (cancel) result.set(new Result("Shader capture cancelled", "cancelled"));
                        done.countDown();
                        return;
                    }
                }
                Message request = Message.obtain(null, 1); request.replyTo = reply;
                request.setData(requestData);
                try { new Messenger(binder).send(request); }
                catch (RemoteException e) { disconnect.accept("Could not send the GPU preparation request: " + e); }
            }
            @Override public void onServiceDisconnected(ComponentName name) {
                disconnect.accept("GPU preparation service disconnected before returning a result");
            }
            @Override public void onBindingDied(ComponentName name) {
                disconnect.accept("Android ended the GPU preparation service binding");
            }
            @Override public void onNullBinding(ComponentName name) {
                disconnect.accept("GPU preparation service returned an empty binding");
            }
        };
        boolean bound = context.bindService(new Intent(context, GpuPrepareService.class), connection, Context.BIND_AUTO_CREATE);
        Result answer;
        try {
            if (!bound) return new Result("GPU preparation service could not bind", "failed");
            for (;;) {
                boolean finished = done.await(100, TimeUnit.MILLISECONDS);
                if (finished && poll == null) { answer = result.get(); break; }
                if (cancelled.getAsBoolean()) { answer = new Result("GPU preparation cancelled", "cancelled"); break; }
                answer = poll == null ? null : poll.get();
                if (answer != null) break;
                if (finished) { answer = result.get(); break; }
            }
        } finally {
            // Unbinding schedules onUnbind; it does not wait for the remote process or its
            // cache lease to end. Keep completion/another bind behind the death notification.
            closing.set(true);
            new Handler(Looper.getMainLooper()).post(() -> {
                IBinder compiler = remote.get();
                if (compiler != null) {
                    try { new Messenger(compiler).send(Message.obtain(null, STOP)); }
                    catch (RemoteException ignored) { /* death notification releases the waiter */ }
                }
                try { context.unbindService(connection); }
                catch (IllegalArgumentException e) { if (bound) throw e; }
                finally { if (compiler == null) exited.countDown(); }
            });
            boolean dead = awaitExit(exited, poll != null);
            if (!dead) {
                int pid = capturePid.get();
                IBinder compiler = remote.get();
                if (pid > 0 && pid == compilerPid(context) && compiler != null && compiler.isBinderAlive())
                    android.os.Process.killProcess(pid);
                dead = awaitExit(exited, true);
                if (!dead) answer = new Result("GPU preparation process did not exit after stopping", "failed");
            }
            if (dead && capturePid.get() > 0) {
                Job.deleteTree(new File(requestData.getString("scratch")));
                try { reapCaptureTemps(new File(requestData.getString("capture"))); }
                catch (IOException e) { answer = new Result("Shader capture unavailable: " + e.getMessage(), "failed"); }
            }
        }
        return answer;
    }
}
