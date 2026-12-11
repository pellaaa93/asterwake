package dev.nxnative.android;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.res.AssetManager;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * FSR 4.1 Lite's files: the host reads the pipeline's SPIR-V, the network's weights and Qualcomm's DSP skeleton from files/fsr4 (vka_ndsr_fsr4.inc; ADSP_LIBRARY_PATH names
 * files/fsr4/adsp, GameActivity). A build made with -PnxFsr4Files=<dir> carries them as assets/fsr4; this puts them there, once for each installed version of the app.
 * A build without those assets does nothing (the files are then put there by hand, as before).
 */
final class Fsr4Payload {
    private static final String TAG = "Fsr4Payload";
    private static final String MARK = ".payload";   // the folder's stamp: the app version and install time its files came from

    private Fsr4Payload() {}

    /** Unpacks assets/fsr4 into files/fsr4 unless this install already did. Never throws: without the files the mode falls back as it does when they are missing. */
    static void ensure(Context c) {
        try {
            AssetManager am = c.getAssets();
            String[] top = am.list("fsr4");
            if (top == null || top.length == 0) return;
            File dir = new File(c.getFilesDir(), "fsr4");
            PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            String stamp = pi.versionName + "/" + pi.lastUpdateTime;
            File mark = new File(dir, MARK);
            if (mark.isFile() && stamp.equals(read(mark)) && new File(dir, "fsr412_lite/weights.bin").isFile() && new File(dir, "adsp").isDirectory()) return;
            long t0 = System.nanoTime();
            int n = copy(am, "fsr4", dir);
            write(mark, stamp);
            Log.i(TAG, n + " files unpacked into " + dir + " in " + (System.nanoTime() - t0) / 1000000 + " ms");
        } catch (Exception e) {
            Log.w(TAG, "FSR 4.1 Lite files not unpacked: " + e);
        }
    }

    /** One asset folder, files and subfolders alike (a list of an asset file is empty); returns the files written. Each file is written beside its place and moved there */
    private static int copy(AssetManager am, String asset, File to) throws IOException {
        String[] names = am.list(asset);
        if (names == null) return 0;
        if (names.length > 0) {
            if (!to.isDirectory() && !to.mkdirs()) throw new IOException("cannot make " + to);
            to.setReadable(true, false); to.setExecutable(true, false);   // the DSP side reads the skeleton through FastRPC from the app's own process; open to others as the files were put by hand
            int n = 0;
            for (String name : names) n += copy(am, asset + "/" + name, new File(to, name));
            return n;
        }
        File tmp = new File(to.getParentFile(), to.getName() + ".part");
        try (InputStream in = am.open(asset); OutputStream out = new FileOutputStream(tmp)) {
            byte[] buf = new byte[1 << 16];
            for (int r; (r = in.read(buf)) > 0; ) out.write(buf, 0, r);
        }
        tmp.setReadable(true, false);
        if (to.exists() && !to.delete()) throw new IOException("cannot replace " + to);
        if (!tmp.renameTo(to)) throw new IOException("cannot move " + tmp + " to " + to);
        return 1;
    }

    private static String read(File f) throws IOException {
        try (InputStream in = new java.io.FileInputStream(f)) {
            byte[] b = new byte[(int) Math.min(f.length(), 256)];
            int n = 0;
            for (int r; n < b.length && (r = in.read(b, n, b.length - n)) > 0; ) n += r;
            return new String(b, 0, n, StandardCharsets.UTF_8);
        }
    }

    private static void write(File f, String s) throws IOException {
        try (OutputStream out = new FileOutputStream(f)) { out.write(s.getBytes(StandardCharsets.UTF_8)); }
    }
}
