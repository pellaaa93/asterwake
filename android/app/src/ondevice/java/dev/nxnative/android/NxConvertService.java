package dev.nxnative.android;

import android.app.AlertDialog;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.ResultReceiver;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.text.NumberFormat;

/** A user-requested conversion in its own process, bound to the screen showing its progress. */
public final class NxConvertService extends Service {
    // Nonnegative ResultReceiver codes carry whole percentages.
    private static final int FAILED = -1, VERIFYING = -2, COMPLETE = 100;
    private final Handler main = new Handler(Looper.getMainLooper());
    private long token;
    private boolean cancelled, running;
    private Runnable ticker;

    @Override public synchronized IBinder onBind(Intent intent) {
        ResultReceiver receiver = intent.getParcelableExtra("result");
        if (!running && receiver != null) {
            running = true;
            cancelled = false;
            Game game = new Game(intent.getStringExtra("title"), intent.getStringExtra("name"),
                    intent.getStringExtra("game"), intent.getStringExtra("pack"));
            new Thread(() -> run(game, receiver), "nx-convert").start();
        } else if (receiver != null) {
            sendError(receiver, Tx.s(R.string.nx_checking));
        }
        return new Binder();
    }

    @Override public boolean onUnbind(Intent intent) {
        cancel();
        return false;
    }

    @Override public void onDestroy() {
        cancel();
        super.onDestroy();
    }

    private synchronized void cancel() {
        cancelled = true;
        if (token != 0) cancelToken(token);
    }

    private synchronized void startProgress(ResultReceiver result) {
        ticker = new Runnable() {
            int last;
            @Override public void run() {
                synchronized (NxConvertService.this) {
                    if (ticker != this || cancelled) return;
                    int value = percent(token);
                    if (value > last) {
                        result.send(value, null);
                        last = value;
                    }
                    main.postDelayed(this, 500);
                }
            }
        };
        main.post(ticker);
    }

    private synchronized void stopProgress() {
        main.removeCallbacks(ticker);
        ticker = null;
    }

    private void run(Game game, ResultReceiver result) {
        File scratch = new File(NxPlayback.archives(this), ".conversion-work");
        String error = null;
        try {
            if (!NxPlayback.canConvert(this, game)) throw new IOException(Tx.s(R.string.nx_build_ids));
            NxPlayback.buildRows(Pack.read(new File(game.packDir)));
            System.loadLibrary("nxconvert_jni");
            synchronized (this) {
                if (cancelled) return;
                token = createToken();
                if (token == 0) throw new IOException(Tx.s(R.string.nx_convert_failed));
            }
            Job.deleteTree(scratch);
            Files.createDirectories(scratch.toPath());
            File archive = new File(scratch, "game.nx");
            long usableMiB = (scratch.getUsableSpace() >> 20) - 1024;
            try (ParcelFileDescriptor fd = NxPlayback.conversionInput(this, game)) {
                long bytes = fd.getStatSize();
                if (bytes <= 0) throw new IOException(Tx.s(R.string.nx_file_missing));
                if (usableMiB < Math.max(128, ((bytes - 1) >> 20) + 1))
                    throw new IOException(Tx.s(R.string.nx_convert_space));
                startProgress(result);
                try {
                    error = convert(fd.getFd(), archive.getPath(), Profile.switch2(game.titleId),
                            (int) Math.min(usableMiB, Integer.MAX_VALUE), token);
                } finally {
                    stopProgress();
                }
            }
            if (error == null) {
                result.send(VERIFYING, null);
                org.json.JSONObject selection = NxPlayback.checkConverted(game, archive);
                synchronized (this) {
                    if (cancelled) return;
                    NxPlayback.useConverted(this, game, archive, selection);
                }
            }
        } catch (IOException | SecurityException | LinkageError e) {
            error = e.getMessage();
            if (error == null) error = Tx.s(R.string.nx_convert_failed);
        } finally {
            Job.deleteTree(scratch);
            synchronized (this) {
                if (token != 0) {
                    freeToken(token);
                    token = 0;
                }
                running = false;
            }
        }
        synchronized (this) {
            if (cancelled) return;
        }
        if (error == null) result.send(COMPLETE, null);
        else sendError(result, error);
    }

    private static void sendError(ResultReceiver receiver, String error) {
        Bundle status = new Bundle();
        status.putString("error", error);
        receiver.send(FAILED, status);
    }

    private static native long createToken();
    private static native int percent(long token);
    private static native void cancelToken(long token);
    private static native void freeToken(long token);
    private static native String convert(int fd, String output, boolean switch2, int tempMiB, long token);

    static Session start(MainActivity activity, Game game, Runnable refresh) {
        if (!NxPlayback.beginCheck()) return null;
        Session session = new Session(activity, refresh);
        Intent intent = new Intent(activity, NxConvertService.class)
                .putExtra("title", game.titleId).putExtra("name", game.name)
                .putExtra("game", game.gameDir).putExtra("pack", game.packDir)
                .putExtra("result", new ResultReceiver(new Handler(Looper.getMainLooper())) {
                    @Override protected void onReceiveResult(int code, Bundle data) {
                        if (code == FAILED) session.finish(data.getString("error"));
                        else if (code == COMPLETE) session.finish(null);
                        else session.progress(code);
                    }
                });
        session.dialog.show();
        session.dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        session.bound = activity.bindService(intent, session, Context.BIND_AUTO_CREATE);
        if (!session.bound) {
            session.finish(Tx.s(R.string.nx_convert_failed));
            return null;
        }
        return session;
    }

    static final class Session implements ServiceConnection, AutoCloseable {
        final MainActivity activity;
        final AlertDialog dialog;
        final Runnable refresh;
        final ProgressBar bar;
        final TextView status, percent;
        final NumberFormat format = NumberFormat.getPercentInstance();
        boolean bound, closed;

        Session(MainActivity activity, Runnable refresh) {
            this.activity = activity;
            this.refresh = refresh;
            LinearLayout box = new LinearLayout(activity);
            box.setOrientation(LinearLayout.VERTICAL);
            LinearLayout line = Ui.row(activity);
            status = Ui.body(activity, Tx.s(R.string.nx_convert_running));
            line.addView(status, Ui.weight());
            percent = Ui.heading(activity, format.format(0));
            percent.setPaddingRelative(Ui.dp(activity, 12), 0, 0, 0);
            line.addView(percent, Ui.wrap());
            box.addView(line, Ui.fill());
            bar = Ui.add(box, Ui.progress(activity), 12);
            bar.setMax(COMPLETE);
            dialog = Ui.sheet(activity, Tx.s(R.string.nx_convert_action), box).setCancelable(false)
                    .setNegativeButton(android.R.string.cancel, (d, w) -> close()).create();
        }

        void progress(int value) {
            if (closed) return;
            if (value == VERIFYING) {
                status.setText(R.string.nx_checking);
                percent.setVisibility(android.view.View.GONE);
                bar.setIndeterminate(true);
            } else {
                percent.setText(format.format(value / 100.0));
                bar.setProgress(value);
            }
        }

        @Override public void onServiceConnected(ComponentName name, IBinder binder) {}
        @Override public void onServiceDisconnected(ComponentName name) {
            finish(Tx.s(R.string.nx_convert_failed));
        }
        @Override public void onBindingDied(ComponentName name) {
            finish(Tx.s(R.string.nx_convert_failed));
        }

        void finish(String error) {
            if (closed) return;
            close();
            if (activity.isFinishing() || activity.isDestroyed()) return;
            refresh.run();
            if (error == null) Toast.makeText(activity, Tx.s(R.string.nx_using_archive), Toast.LENGTH_SHORT).show();
            else activity.error(Tx.s(R.string.nx_read_failed, error));
        }

        @Override public void close() {
            if (closed) return;
            closed = true;
            if (bound) activity.unbindService(this);
            dialog.dismiss();
            NxPlayback.endCheck();
        }
    }
}
