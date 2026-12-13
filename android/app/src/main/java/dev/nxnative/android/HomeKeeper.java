package dev.nxnative.android;

import android.content.ComponentName;
import android.content.ContentProviderClient;
import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.content.res.Resources;
import android.os.SystemClock;

/**
 * Keeps the system's Recents app (the stock home screen) alive while a game runs. SystemUI binds it, so it ranks just after the game (oom_score_adj 100) and starts again
 * the moment it ends: on a 12 GB device short of memory Android ended it two to three times a second for as long as the game ran, and each start took about 100 MB and read
 * its files back from flash, which kept the memory short and in the end cost the game (docs/reference/memory.md). A held provider of it ranks it with the game instead.
 */
final class HomeKeeper {
    private static final long CHECK_MS = 2000;
    private static ContentProviderClient held;   // the home-keeper thread's

    static void start(Context c) {
        ContentResolver r = c.getApplicationContext().getContentResolver();
        PackageManager pm = c.getPackageManager();
        Thread t = new Thread(() -> {   // off the UI thread: taking a provider waits for its process to start
            String authority = authority(pm);
            Native.note("home screen app: " + (authority == null ? "no provider to hold" : "held by " + authority));
            while (authority != null) { hold(r, authority); SystemClock.sleep(CHECK_MS); }
        }, "home-keeper");
        t.setDaemon(true);
        t.start();
    }
    /** Takes the provider again before letting go of the last one: the same one while its process lives, a new one after it ended. Unstable: the game does not end with it */
    private static void hold(ContentResolver r, String authority) {
        ContentProviderClient next = null;
        try { next = r.acquireUnstableContentProviderClient(authority); }
        catch (RuntimeException e) { android.util.Log.w("home-keeper", authority, e); }
        if (held != null) held.close();
        held = next;
    }
    /** The first provider of the Recents app that any app may use, or null */
    private static String authority(PackageManager pm) {
        try {
            int id = Resources.getSystem().getIdentifier("config_recentsComponentName", "string", "android");
            ComponentName n = id == 0 ? null : ComponentName.unflattenFromString(Resources.getSystem().getString(id));
            ProviderInfo[] all = n == null ? null : pm.getPackageInfo(n.getPackageName(), PackageManager.GET_PROVIDERS).providers;
            if (all != null) for (ProviderInfo p : all) if (p.exported && p.readPermission == null && p.authority != null) return p.authority.split(";")[0];
        } catch (PackageManager.NameNotFoundException | RuntimeException e) { android.util.Log.w("home-keeper", "no Recents app", e); }
        return null;
    }
}
