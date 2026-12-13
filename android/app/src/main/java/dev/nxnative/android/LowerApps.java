package dev.nxnative.android;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.ActivityOptions;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.GridView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.text.Collator;
import java.util.ArrayList;
import java.util.List;

/**
 * The player's apps, to open one on the Thor's lower screen beside a game. ThorLowerScreen sleeps under the app and is back when the app closes, so the lower screen's
 * home never starts. Touch only: that window takes no key. The icons are in memory only while this is open
 */
final class LowerApps extends LinearLayout {
    private static final int COLUMNS = 4, ICON_DP = 48, CLOSE_MS = 15000;   // closes by itself when left alone
    private final Activity page;
    private final Runnable close;
    private final int display;

    private static final class App {
        final String name;
        final Drawable icon;
        final Intent start;

        App(String name, Drawable icon, Intent start) {
            this.name = name;
            this.icon = icon;
            this.start = start;
        }
    }

    LowerApps(Activity page, Runnable close) {
        super(page);
        this.page = page;
        this.close = close;
        display = page.getDisplay().getDisplayId();
        setOrientation(VERTICAL);
        setBackgroundColor(Color.BLACK);
        setClickable(true);   // not the page under it
        GridView grid = new GridView(page);
        grid.setNumColumns(COLUMNS);
        addView(grid, new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f));
        TextView done = new TextView(page);
        done.setText(R.string.common_close);
        done.setTextColor(Color.WHITE);
        done.setTextSize(16);
        done.setGravity(Gravity.CENTER);
        done.setBackgroundColor(0xFF202020);
        int gap = Ui.dp(page, 16);
        done.setPadding(gap, gap, gap, gap);
        done.setOnClickListener(v -> close.run());
        addView(done, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        postDelayed(close, CLOSE_MS);
        new Thread(() -> {
            List<App> apps = load();
            page.runOnUiThread(() -> show(grid, apps));
        }, "lower-apps").start();
    }

    private List<App> load() {
        PackageManager pm = page.getPackageManager();
        ActivityManager am = page.getSystemService(ActivityManager.class);
        ResolveInfo home = pm.resolveActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY);
        int size = Ui.dp(page, ICON_DP);
        List<App> apps = new ArrayList<>();
        for (ResolveInfo found : pm.queryIntentActivities(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)) {
            ActivityInfo app = found.activityInfo;
            if (app.packageName.equals(page.getPackageName()) || home != null && app.packageName.equals(home.activityInfo.packageName)) continue;   // both put the game away
            Intent start = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setClassName(app.packageName, app.name)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            if (!am.isActivityStartAllowedOnDisplay(page, display, start)) continue;
            Bitmap icon = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);   // an icon as it is loaded can be far larger
            Drawable full = found.loadIcon(pm);
            full.setBounds(0, 0, size, size);
            full.draw(new Canvas(icon));
            BitmapDrawable small = new BitmapDrawable(getResources(), icon);
            small.setBounds(0, 0, size, size);
            apps.add(new App(found.loadLabel(pm).toString(), small, start));
        }
        Collator order = Collator.getInstance();
        apps.sort((a, b) -> order.compare(a.name, b.name));
        return apps;
    }

    private void show(GridView grid, List<App> apps) {
        grid.setAdapter(new ArrayAdapter<App>(page, 0, apps) {
            @Override public View getView(int at, View old, ViewGroup parent) {
                TextView cell = old == null ? cell() : (TextView) old;
                cell.setText(getItem(at).name);
                cell.setCompoundDrawables(null, getItem(at).icon, null, null);
                return cell;
            }
        });
        grid.setOnItemClickListener((list, cell, at, id) -> open(apps.get(at)));
    }

    private TextView cell() {
        TextView cell = new TextView(page);
        int gap = Ui.dp(page, 8);
        cell.setPadding(gap, 2 * gap, gap, 2 * gap);
        cell.setCompoundDrawablePadding(gap);
        cell.setGravity(Gravity.CENTER_HORIZONTAL);
        cell.setTextColor(Color.WHITE);
        cell.setTextSize(13);
        cell.setLines(2);
        cell.setEllipsize(TextUtils.TruncateAt.END);
        return cell;
    }

    private void open(App app) {
        try {
            page.startActivity(app.start, ActivityOptions.makeBasic().setLaunchDisplayId(display).toBundle());
        } catch (ActivityNotFoundException | SecurityException e) {   // removed or locked since the list was made
            android.util.Log.w("lowerapps", "not opened: " + app.start, e);
        }
        close.run();
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        removeCallbacks(close);
        postDelayed(close, CLOSE_MS);
        return super.dispatchTouchEvent(event);
    }

    @Override protected void onDetachedFromWindow() {
        removeCallbacks(close);
        super.onDetachedFromWindow();
    }
}
