package dev.nxnative.android;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.View;

/**
 * The main screen's background: a pixel starfield on the slowly drifting, tilted grid of BananaGrid. Each cell holds one star, nudged off the cell's centre
 * so the field does not read as a lattice: mostly still dots, about one in seven twinkles (it flares into a small star now and then), and every 9 s a
 * shooting star crosses with a short wake. A tap near a star bursts it ({@link #popAt}; the hit test uses the cell's centre, within BananaGrid.HIT_DP):
 * square sparks fly out and the star fades back in 5 s later.
 * Stars are squares of whole screen pixels at whole-pixel positions, never rotated or smoothed, so they stay crisp pixel art while the grid drifts.
 * It animates only between {@link #setRunning} true and false (the activity's onResume / onPause, so never while a game runs over it) and only while the
 * system's animations are on; otherwise it is a still picture of dots. Nothing is allocated per frame.
 */
public final class BananaBackgroundView extends View implements Choreographer.FrameCallback {
    private static final long POP_MS = 260, RESPAWN_MS = 5000, GROW_MS = 380;   // a burst star flies apart, stays away 5 s, then fades back in
    private static final int SPARKS = 8;                                          // square sparks flying out of a burst
    private static final long MIN_FRAME_NS = 15_000_000L;                         // at most ~60 redraws a second on 90 / 120 Hz panels
    private static final long IDLE_FRAME_MS = 32;   // slow drift can skip display frames, taps still animate at full speed
    private long burstUntil;
    private static final float PIXEL_DP = 2f;                                     // one star pixel
    private static final float JITTER = 0.18f;                                    // how far a star sits off its cell's centre, in cell sizes (at most ~28 dp, inside HIT_DP)
    private static final double TWINKLE_S = 4.8, SHOOT_EVERY_S = 9, SHOOT_S = 1.25;
    private static final float SHOOT_DP = 160f;                                   // how far a shooting star travels, down and to the left
    private static final int[] WAKE = {230, 191, 153, 115, 82, 51, 26};           // the wake's pixels behind a shooting star's head, head to tail (alpha)
    private static final int[] ALPHA_NIGHT = {64, 90, 115, 140, 165, 180}, ALPHA_DAY = {90, 115, 140, 165, 190, 210};

    private final Paint paint = new Paint();   // no anti-aliasing: whole-pixel squares
    private final float density;
    private final int px;                      // one star pixel, in screen pixels
    private final boolean night;
    private final int lilac, pink, mint, head; // the palette's primary, deep primary and ready colours; the shooting star's head
    private boolean wanted, attached, posted;
    private long lastNs;
    private double phase;   // seconds of drift so far
    private final java.util.HashMap<Long, Long> popped = new java.util.HashMap<>();   // BananaGrid.key → uptime (ms) of its burst
    private Runnable onPop;
    private Bitmap picture;   // the user's background (Prefs.background 2), else null
    private int mode;         // Prefs.background: 0 stars, 1 plain, 2 picture
    private final Paint scrim = new Paint(), picPaint = new Paint(Paint.FILTER_BITMAP_FLAG);

    public BananaBackgroundView(Context c) {
        super(c);
        density = getResources().getDisplayMetrics().density;
        px = Math.max(1, Math.round(PIXEL_DP * density));
        night = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        lilac = c.getColor(R.color.bn_banana);
        pink = c.getColor(R.color.bn_banana_deep);
        mint = c.getColor(R.color.bn_leaf);
        head = night ? 0xFFFFFFFF : c.getColor(R.color.bn_accent);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    /** The background the user chose (Prefs.background): the stars, nothing, or their picture under a veil that keeps the text readable */
    public void setLook(int m) {
        mode = m;
        picture = null;
        if (m == 2) {
            java.io.File f = UiLook.backgroundFile(getContext());
            if (f.isFile()) picture = android.graphics.BitmapFactory.decodeFile(f.getPath());
            if (picture == null) mode = 1;
        }
        scrim.setColor(getContext().getColor(R.color.bn_bg));
        scrim.setAlpha(150);
        update();
        invalidate();
    }

    /** Animates while true and the system's animations are on (Settings: remove animations / animator duration scale 0 = still). */
    public void setRunning(boolean on) {
        wanted = on;
        update();
    }

    private boolean running() { return mode == 0 && wanted && attached && ValueAnimator.areAnimatorsEnabled(); }

    private void update() {
        boolean running = running();
        if (running && !posted) {
            lastNs = 0;
            posted = true;
            Choreographer.getInstance().postFrameCallback(this);
        } else if (!running && posted) {
            posted = false;
            Choreographer.getInstance().removeFrameCallback(this);
        }
    }

    @Override public void doFrame(long nowNs) {
        posted = false;
        if (!running()) return;
        if (lastNs == 0) lastNs = nowNs;
        long dt = nowNs - lastNs;
        if (dt >= MIN_FRAME_NS) {
            phase += Math.min(dt, 100_000_000L) / 1e9;   // a long stall does not jump
            lastNs = nowNs;
            invalidate();
        }
        posted = true;
        if (SystemClock.uptimeMillis() < burstUntil) Choreographer.getInstance().postFrameCallback(this);
        else Choreographer.getInstance().postFrameCallbackDelayed(this, IDLE_FRAME_MS);
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        attached = true;
        update();
    }

    @Override protected void onDetachedFromWindow() {
        attached = false;
        update();
        super.onDetachedFromWindow();
    }

    /** Called once for each star burst (the launcher counts it and gives a light tick) */
    public void setOnPop(Runnable r) { onPop = r; }

    /**
     * A tap at (x, y) in this view's coordinates: bursts the star of the cell under it, if it is not already burst or coming back.
     * It flies apart (see {@link #drawStar}), stays away for 5 s, then fades back in; the burst is pinned to its grid cell, so it drifts with the grid.
     * @return true when a star burst
     */
    public boolean popAt(float x, float y) {
        long k = BananaGrid.hit(x, y, getWidth(), getHeight(), phase * BananaGrid.SPEED_X_DP * density, phase * BananaGrid.SPEED_Y_DP * density, density);
        if (mode != 0 || k == BananaGrid.NONE) return false;
        long now = SystemClock.uptimeMillis();
        Long at = popped.get(k);
        if (at != null && now - at < RESPAWN_MS + GROW_MS) return false;
        popped.put(k, now);
        burstUntil = now + POP_MS;
        invalidate();
        if (!running()) postInvalidateDelayed(RESPAWN_MS + GROW_MS);   // a still picture: the star comes back without an animation
        if (onPop != null) onPop.run();
        return true;
    }

    /** A cell's own random bits, the same for its row and column every frame */
    private static int hash(int row, int col) {
        int h = row * 0x27D4EB2D ^ col * 0x165667B1;
        h ^= h >>> 15;
        h *= 0x85EBCA6B;
        h ^= h >>> 13;
        h *= 0xC2B2AE35;
        return h ^ (h >>> 16);
    }

    private void square(Canvas canvas, int x, int y, int color, int alpha) {
        paint.setColor(color);
        paint.setAlpha(alpha);
        canvas.drawRect(x, y, x + px, y + px, paint);
    }

    /** One star with its centre pixel at (x, y): stage 0 a dot, 1 a small cross, 2 the flare (the cross with dim tips and dim corners) */
    private void star(Canvas canvas, int x, int y, int color, int alpha, int stage) {
        square(canvas, x, y, color, alpha);
        if (stage == 0) return;
        square(canvas, x - px, y, color, alpha);
        square(canvas, x + px, y, color, alpha);
        square(canvas, x, y - px, color, alpha);
        square(canvas, x, y + px, color, alpha);
        if (stage == 1) return;
        int tip = alpha * 45 / 100, corner = alpha * 30 / 100;
        square(canvas, x - 2 * px, y, color, tip);
        square(canvas, x + 2 * px, y, color, tip);
        square(canvas, x, y - 2 * px, color, tip);
        square(canvas, x, y + 2 * px, color, tip);
        square(canvas, x - px, y - px, color, corner);
        square(canvas, x + px, y - px, color, corner);
        square(canvas, x - px, y + px, color, corner);
        square(canvas, x + px, y + px, color, corner);
    }

    /** A cell's star at this time: its colour, brightness and twinkle come from the cell's bits; a burst flies apart, then is gone, then fades back in */
    private void drawStar(Canvas canvas, int x, int y, int h, Long at, long now, boolean anim) {
        int tone = h & 7;
        int color = tone == 6 ? mint : tone >= 4 && tone < 6 ? pink : lilac;
        int alpha = (night ? ALPHA_NIGHT : ALPHA_DAY)[((h >>> 3) & 0x7FFF) % 6];
        if (at != null) {
            long age = now - at;
            if (age < POP_MS && anim) {   // burst: square sparks fly out while fading
                float t = age / (float) POP_MS, e = 1f - (1f - t) * (1f - t), reach = BananaGrid.HIT_DP * density * 0.8f * e;
                int sparkAlpha = Math.round(Math.min(255f, alpha * 1.6f) * (1f - t));
                for (int s = 0; s < SPARKS; s++) {
                    double a = s * 2 * Math.PI / SPARKS + 0.4;
                    square(canvas, x + (int) Math.round(Math.cos(a) * reach), y + (int) Math.round(Math.sin(a) * reach), s % 2 == 0 ? color : pink, sparkAlpha);
                }
                return;
            }
            if (age < RESPAWN_MS || !anim && age < RESPAWN_MS + GROW_MS) return;   // gone
            alpha = Math.round(alpha * Math.min(1f, (age - RESPAWN_MS) / (float) GROW_MS));   // back: fades in
        }
        int stage = 0;
        if (anim && ((h >>> 6) & 0x7FFF) % 7 == 0) {   // a twinkler: a dot that flares for a moment every 4.8 s, each on its own beat
            double t = ((phase + ((h >>> 9) & 1023) / 1024.0 * TWINKLE_S) % TWINKLE_S) / TWINKLE_S;
            stage = t >= 0.76 && t < 0.84 ? 2 : t >= 0.70 && t < 0.90 ? 1 : 0;
        }
        star(canvas, x, y, color, alpha, stage);
    }

    /** Every 9 s for 1.25 s: a bright head and a fading wake, crossing down and to the left near the top of the screen */
    private void shootingStar(Canvas canvas, int w, int h) {
        long n = (long) Math.floor(phase / SHOOT_EVERY_S);
        double t = (phase - n * SHOOT_EVERY_S) / SHOOT_S;
        if (t >= 1) return;
        int bits = hash((int) n, 0x5EED);
        int travel = Math.round(SHOOT_DP * density * (float) t);
        int x = Math.round(w * (0.45f + 0.4f * ((bits & 255) / 255f))) - travel, y = Math.round(h * (0.04f + 0.12f * (((bits >>> 8) & 255) / 255f))) + travel;
        x -= Math.floorMod(x, px);   // on the star pixel grid, so the wake does not shimmer
        y -= Math.floorMod(y, px);
        float fade = (float) Math.min(1, Math.min(t / 0.08, (1 - t) / 0.2));
        square(canvas, x, y, head, Math.round(255 * fade));
        for (int i = 0; i < WAKE.length; i++) square(canvas, x + (i + 1) * px, y - (i + 1) * px, lilac, Math.round(WAKE[i] * fade));
    }

    @Override protected void onDraw(Canvas canvas) {
        int w = getWidth(), h = getHeight();
        if (w == 0 || h == 0) return;
        if (mode == 2 && picture != null) {   // centre-crop, then the veil
            float k = Math.max(w / (float) picture.getWidth(), h / (float) picture.getHeight());
            canvas.save();
            canvas.translate((w - picture.getWidth() * k) / 2f, (h - picture.getHeight() * k) / 2f);
            canvas.scale(k, k);
            canvas.drawBitmap(picture, 0, 0, picPaint);
            canvas.restore();
            canvas.drawRect(0, 0, w, h, scrim);
            return;
        }
        if (mode != 0) return;
        float step = BananaGrid.STEP_DP * density, row = BananaGrid.ROW_DP * density;
        // Each cell has an absolute row and column (BananaGrid), which do not change as the drift wraps: that is how a burst stays on its star.
        // Positions are worked out in grid space, turned by the grid's tilt onto the screen and rounded to whole pixels; the stars themselves are not turned.
        double wx = phase * BananaGrid.SPEED_X_DP * density, wy = phase * BananaGrid.SPEED_Y_DP * density;
        int shiftC = (int) Math.floor(wx / step), shiftR = (int) Math.floor(wy / (2 * row));
        float cx = w / 2f, cy = h / 2f, reach = (float) Math.hypot(w, h) / 2f + step;
        int cols = (int) Math.ceil(reach / step) + 1, rows = 2 * ((int) Math.ceil(reach / row / 2) + 1);
        double tilt = Math.toRadians(BananaGrid.GRID_DEG), cos = Math.cos(tilt), sin = Math.sin(tilt);
        int margin = 3 * px;
        long now = SystemClock.uptimeMillis();
        boolean anim = running();
        if (!popped.isEmpty()) popped.values().removeIf(at -> now - at >= RESPAWN_MS + GROW_MS);   // back: forgotten
        for (int r = -rows; r <= rows; r++) {
            int rowId = r - 2 * shiftR - 1;
            for (int c = -cols; c <= cols; c++) {
                int colId = c - shiftC - 1, bits = hash(rowId, colId);
                double gx = BananaGrid.centreX(rowId, colId, step, wx) + (((bits >>> 12) & 255) / 255.0 - 0.5) * 2 * JITTER * step;
                double gy = BananaGrid.centreY(rowId, row, wy) + (((bits >>> 20) & 255) / 255.0 - 0.5) * 2 * JITTER * row;
                int x = (int) Math.round(cx + gx * cos - gy * sin) - px / 2, y = (int) Math.round(cy + gx * sin + gy * cos) - px / 2;
                if (x < -margin || y < -margin || x > w + margin || y > h + margin) continue;
                drawStar(canvas, x, y, bits, popped.isEmpty() ? null : popped.get(BananaGrid.key(rowId, colId)), now, anim);
            }
        }
        if (anim) shootingStar(canvas, w, h);
    }
}
