package dev.nxnative.android;

import android.content.Context;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.channels.FileLock;

/** Bundled driver selection: the default on every Adreno 6xx-8xx phone (startsOnBundled), first tuned on the Snapdragon 8 Gen 2 Thor. The per-game settings it used to add (addOotDefaults, addKirbyDefaults, until 0.3.51-aw208) are each game's
 *  profile options now, recommended on the Adreno 740 by game.tsv recommend rows and shown in Game settings */
final class ThorProfile {
    static final String OOT = "0400486024DEC000";
    private static final String KIRBY_AIR_RIDERS = "040077201BE50000";
    /** The bundled driver and the Thor's default since aw404: our Turnip build of Mesa c5ef4bd with the Adreno 6xx, 7xx and 8xx support of StevenMXZ's Turnip v27.0.0-R3
     *  (android/tools/thor-turnip/universal). With the wait for idle after each occlusion query end: the GPU hung twice without it (the _oq in the name is the first
     *  test builds', which left it out; picks and pipeline caches are stored under it). Against OQ on Ocarina's route on the
     *  Thor (2026-12-10, two runs each): 25.7 fps against 24.7, 6 frames over 100 ms against 40 */
    static final String DRIVER = "Turnip_c5ef4bd_universal_oq";
    /** The default before it (aw391 to aw403), kept as the backup in every game's driver picker (NX_THOR_DRIVER_OQ): Mesa 944ddb8, also without the occlusion query wait
     *  (android/tools/thor-turnip/build.sh oq) */
    static final String OQ = "Turnip_944ddb8_aw_oqnowfi";
    /** Kirby Air Riders' default (NX_THOR_DRIVER_R3): Turnip v27.0.0-20261117-r3 (Mesa 01638af, the bundled driver until 0.3.51-aw186). Its menus' one-time lighting
     *  bake comes out faded on the Mesa 944ddb8 builds and right on this one (2026-12-05); no host or profile cause found, the host's pool fixes check no driver */
    static final String R3 = "Mesa_Turnip_v27.0.0-20261117-r3";
    /** The bundled driver Ocarina and Kirby start on without a pick of their own (the main screen's pick does not count): R3 for Kirby when the APK has it, else DRIVER */
    static String driverFor(String title) { return KIRBY_AIR_RIDERS.equals(title) && BuildConfig.NX_THOR_DRIVER_R3 ? R3 : DRIVER; }
    private static String assetOf(String name) { return R3.equals(name) ? "thor/turnip-r3.zip" : "thor/turnip.zip"; }
    /** What the driver picker shows for our own builds, null for any other folder (R3 keeps its own name). Their folders stay the IDs a game's pick stores */
    static String label(String folder) {
        return DRIVER.equals(folder) ? Tx.s(R.string.thor_driver_default) : OQ.equals(folder) ? Tx.s(R.string.thor_driver_oq) : null;
    }
    /** An Adreno GPU behind Qualcomm's KGSL kernel driver, the interface the bundled builds open. kgsl is its device node and gpuModel the kernel's name for the GPU
     *  ("Adreno740v2", vka_driver.c reads it too), fields so the tests can point them at files of their own */
    static String kgsl = "/dev/kgsl-3d0", gpuModel = "/sys/class/kgsl/kgsl-3d0/gpu_model";
    private static boolean onAdreno() { return new File(kgsl).exists(); }
    /** The phones every game starts on DRIVER (since 2026-12-11; before, the Thor and the Retroid Pocket 6 only): any Adreno of the 6xx, 7xx and 8xx families the build
     *  supports. Turnip has no Adreno 5xx or older, so those keep the phone's own driver; a model that cannot be read counts as supported. Tested on the Thor's 740 */
    private static boolean startsOnBundled() {
        if (!onAdreno()) return false;
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("Adreno\\D*(\\d{3})").matcher(new String(java.nio.file.Files.readAllBytes(new File(gpuModel).toPath()), java.nio.charset.StandardCharsets.UTF_8));
            return !m.find() || Integer.parseInt(m.group(1)) >= 600;
        } catch (IOException | RuntimeException e) { return true; }
    }
    private static boolean supportsBundledDriver(String title) {
        return (OOT.equals(title) || KIRBY_AIR_RIDERS.equals(title)) && startsOnBundled();
    }
    /** The main screen's driver until the player picks one there (GpuDriver.selected), so every game's without a pick: DRIVER where startsOnBundled, else the phone's own */
    static String mainDefault() { return BuildConfig.NX_THOR_DRIVER && startsOnBundled() ? DRIVER : ""; }
    private static boolean present(Context c, String name) {
        File driver = new File(GpuDriver.root(c), name);
        return new File(driver, "meta.json").isFile() && new File(driver, "libvulkan_freedreno.so").isFile();
    }
    static boolean needsDriver(Context c, String title) {
        return BuildConfig.NX_THOR_DRIVER && supportsBundledDriver(title) && GpuDriver.choice(c, title) == null && !present(c, driverFor(title));
    }
    /** The game's Thor default, which only its own pick (GpuDriver.choice, checked first) replaces: the main screen's pick, which every driver install also sets, does not */
    static boolean bundledSelected(Context c, String title) {
        return supportsBundledDriver(title) && present(c, driverFor(title));
    }
    // The importer and game run in separate processes and may first request the same archive concurrently.
    static synchronized void ensureDriver(Context c, String title) throws IOException {
        if (needsDriver(c, title)) installOnce(c, driverFor(title), assetOf(driverFor(title)));
    }
    /** The bundled builds on any Adreno phone, so every game's driver picker lists them (DRIVER is the default on the 6xx, 7xx and 8xx: startsOnBundled); a
     *  removed one comes back at the next start, as the bundled companions do. Reads files: off the UI thread */
    static synchronized void ensureBundled(Context c) throws IOException {
        if (!onAdreno()) return;
        for (String[] b : bundled()) installOnce(c, b[0], b[1]);
        dropRetired(c);
    }
    /** A build an older APK bundled (it has our stamp) and this one does not goes, unless a game or the main screen has it picked */
    private static void dropRetired(Context c) {
        File[] dirs = GpuDriver.root(c).listFiles();
        if (dirs == null) return;
        java.util.Set<Object> keep = new java.util.HashSet<>(Prefs.of(c).getAll().values());
        for (String[] b : bundled()) keep.add(b[0]);
        for (File d : dirs) if (!keep.contains(d.getName()) && new File(d, BUNDLED_STAMP).isFile()) DriverZip.deleteTree(d);
    }
    /** The builds this APK bundles: folder, asset */
    private static java.util.List<String[]> bundled() {
        java.util.List<String[]> l = new java.util.ArrayList<>();
        if (BuildConfig.NX_THOR_DRIVER) l.add(new String[] {DRIVER, "thor/turnip.zip"});
        if (BuildConfig.NX_THOR_DRIVER_OQ) l.add(new String[] {OQ, "thor/turnip-oq.zip"});
        if (BuildConfig.NX_THOR_DRIVER_R3) l.add(new String[] {R3, assetOf(R3)});
        return l;
    }
    /** A bundled build installed by an older APK (its stamp another version code): the game's start installs them again (GameActivity.readinessHold) before it opens
     *  a driver, so a start that never opened the launcher after an update does not run the old build. A few small file reads */
    static boolean staleBundled(Context c) {
        if (!onAdreno()) return false;
        String version = String.valueOf(BuildConfig.VERSION_CODE);
        for (String[] b : bundled()) if (present(c, b[0]) && !version.equals(readStamp(stamp(c, b[0])))) return true;
        return false;
    }
    private static File stamp(Context c, String name) { return new File(new File(GpuDriver.root(c), name), BUNDLED_STAMP); }
    private static final String BUNDLED_STAMP = ".bundled";   // the version code of the APK that installed a bundled driver (a dot file: no zip entry can write it)
    private static String readStamp(File f) {
        try { return new String(java.nio.file.Files.readAllBytes(f.toPath()), java.nio.charset.StandardCharsets.UTF_8).trim(); } catch (IOException e) { return null; }
    }
    private static void installOnce(Context c, String name, String asset) throws IOException {
        try (RandomAccessFile lock = new RandomAccessFile(new File(c.getFilesDir(), "thor-driver-install.lock"), "rw");
             FileLock held = lock.getChannel().lock()) {
            // A build this APK did not install (an older APK's: the same folder name, another library) is installed again, so a driver change reaches phones that had the
            // driver; GpuDriver.install moves the old folder aside first, so a game still running on it keeps its open files
            File stamp = stamp(c, name);
            String version = String.valueOf(BuildConfig.VERSION_CODE);
            if (present(c, name) && version.equals(readStamp(stamp))) return;
            try (InputStream in = c.getAssets().open(asset)) { GpuDriver.install(c, in, name); }
            // (an unwritten stamp only installs it again at the next start: the driver itself is in place)
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(stamp)) { out.write(version.getBytes(java.nio.charset.StandardCharsets.UTF_8)); }
            catch (IOException e) { Log.w("nxnative", "bundled driver " + name + ": stamp not written", e); }
        }
    }
    /** ownDriver: the phone's own driver is the pick. It keeps the host's pipeline defaults: the prewarm is off for Qualcomm's before 512.800 (vka_pso.c), the Thor's own */
    private ThorProfile() {}
}
