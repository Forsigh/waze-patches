package io.github.forsigh.waze.extension.audioapps.drive;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import io.github.forsigh.waze.extension.audioapps.radars.RadarApi;
import io.github.forsigh.waze.extension.audioapps.settings.ForsighSettings;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Locale;

/**
 * Average speed zone bar - Forsigh Patches row "Average speed zone bar".
 *
 * <p>Panel switch: {@code avg_zone_bar_on} in {@code forsigh_settings} (off by default, live).
 * Independent of Driving assistant and Speed cameras switches. Uses our own {@link Hud} for the
 * phone and our own bitmap inside Waze's own Android Auto bottom pill on the car.
 *
 * <p>Native feeds used (re-anchored and verified on Waze 5.29.5.0 and 5.30.0.0):
 * <ul>
 *   <li>{@code AverageSpeedCameraNativeManager} update callback ({@code getPercent},
 *       {@code getLeftDistance}, {@code getRecommendedSpeed} on the update object) and its
 *       0-argument clear callback.</li>
 *   <li>{@code InsightsInfraNativeManager} segment insight update callback: entries whose
 *       {@code id.segmentTypeValue == 7} (AVERAGE_SPEED_CAMERA) and
 *       {@code positionRelativeToSegmentValue == 1} (WITHIN) give remaining distance.</li>
 *   <li>{@code LocationSensorNativeManagerBase.updateSpeedometerJNI} for live zone average speed,
 *       road limit, and whether the car is currently inside a zone (works without Radarbot).</li>
 * </ul>
 *
 * PROVENANCE (idea/seams only, GPLv3): the native average-speed update/insight hook choices, the
 * 6% / 6 km/h default tolerance and replacing Waze's car pill bitmap through the holder's public
 * {@code (Bitmap)} constructor were inspired by bearinmindcat/morphe-patches v2.10.6 (GPLv3),
 * WazeZoneBarPatch / ZoneBar. No code, layout, screen or logic is copied from it; its legacy class
 * {@code NavigationInfoNativeManager} does not exist on 5.29/5.30 and is not used here.
 * See CREDITS.md.
 */
public final class ZoneBarLive {
    private static final String TAG = "ForsighZoneBar";
    public static final String PREF_KEY = "avg_zone_bar_on";
    private static final String HUD_ID = "avg-zone-bar";

    private static final long LEGACY_STALE_MS = 90_000L;
    private static final long INSIGHT_STALE_MS = 30_000L;
    private static final long SPEEDO_STALE_MS = 8_000L;

    private static final int SEGMENT_TYPE_AVG_CAMERA = 7;
    private static final int POSITION_WITHIN = 1;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Object LOCK = new Object();

    private static volatile boolean started;
    private static volatile Context app;
    private static volatile Snapshot snapshot;
    private static volatile Context carContext;
    private static volatile boolean carNight = true;
    private static volatile int carPillCalls;
    private static volatile int carPillWraps;
    private static volatile boolean hudShowing;

    // Legacy zone update inputs
    private static boolean legacyActive;
    private static long legacyAt;
    private static int legacyPct = -1;
    private static int legacyLeftM = -1;
    private static int legacyRecSpeed = -1;

    // Insights zone inputs
    private static long insightAt;
    private static int insightLeftM = -1;
    private static int insightEntryLeftM = -1;
    private static long insightSegKey = Long.MIN_VALUE;

    // Speedometer inputs
    private static long speedoAt;
    private static boolean speedoHasAvg;
    private static int speedoAvgParam = -1;
    private static int speedoLimitShown = -1;
    private static volatile boolean metric = true;

    // Cached reflection methods, resolved once from the proto class's own loader
    private static volatile Method mPercent, mLeft, mRecSpeed;
    private static volatile Method mInfoList, mInfoId, mIdType, mPosRel, mRemain;

    private static long lastLogAt;
    private static long lastWrapLogAt;
    private static boolean lastLoggedInZone;

    private ZoneBarLive() {
    }

    // ------------------------------------------------------------------ patch-baked defaults
    // Bodies of these three methods are rewritten from the patch's Morphe options.

    public static int defaultTolerancePercent() {
        return 6;
    }

    public static int defaultToleranceMin() {
        return 6;
    }

    public static boolean defaultCarBar() {
        return true;
    }

    /** Immutable snapshot read by both the phone renderer and the car-pill wrapper thread. */
    private static final class Snapshot {
        final boolean inZone;
        final int avgKmh;
        final int limitKmh;
        final int leftM;
        final float progress;
        final int band;
        final String source;

        Snapshot(boolean inZone, int avgKmh, int limitKmh, int leftM, float progress, int band, String source) {
            this.inZone = inZone;
            this.avgKmh = avgKmh;
            this.limitKmh = limitKmh;
            this.leftM = leftM;
            this.progress = progress;
            this.band = band;
            this.source = source;
        }
    }

    // ------------------------------------------------------------------ hooks (never throw)

    /** MainActivity.onCreate hook: starts our 1s loop and makes sure Hud's host lifecycle is up. */
    public static void startNow(Context context) {
        try {
            if (context != null && app == null) app = context.getApplicationContext();
            if (started) return;
            synchronized (LOCK) {
                if (started) return;
                started = true;
            }
            // Hud attaches to MainActivity and ticks through Drive's lifecycle loop. All Drive
            // features read their own DriveConfig switches (all false by default), so calling
            // Drive.startNow() turns no Driving assistant feature on and asks for no GPS fixes.
            try {
                Drive.startNow();
            } catch (Throwable t) {
                Log.w(TAG, "Drive.startNow skipped: " + t);
            }
            MAIN.post(TICK);
            Log.i(TAG, "zone bar hooks up");
        } catch (Throwable t) {
            Log.w(TAG, "startNow failed", t);
        }
    }

    /** AverageSpeedCameraNativeManager zone update (already parsed proto). */
    public static void onLegacyUpdate(Object update) {
        try {
            if (update == null) return;
            Method mp = method(update.getClass(), "getPercent", mPercent);
            Method ml = method(update.getClass(), "getLeftDistance", mLeft);
            Method mr = method(update.getClass(), "getRecommendedSpeed", mRecSpeed);
            if (mp != null) mPercent = mp;
            if (ml != null) mLeft = ml;
            if (mr != null) mRecSpeed = mr;
            int pct = mp != null ? asInt(mp.invoke(update), -1) : -1;
            int left = ml != null ? asInt(ml.invoke(update), -1) : -1;
            int rec = mr != null ? asInt(mr.invoke(update), -1) : -1;
            boolean first;
            synchronized (LOCK) {
                first = !legacyActive;
                legacyActive = true;
                legacyAt = SystemClock.elapsedRealtime();
                if (pct >= 0) legacyPct = pct;
                if (left >= 0) legacyLeftM = left;
                if (rec > 0) legacyRecSpeed = rec;
            }
            recompute();
            if (first) {
                Log.i(TAG, "native legacy zone update: percent=" + pct + " leftM=" + left + " rec=" + rec);
            }
            requestRender();
        } catch (Throwable t) {
            Log.w(TAG, "onLegacyUpdate: " + t);
        }
    }

    /** AverageSpeedCameraNativeManager 0-arg clear callback. */
    public static void onLegacyClear() {
        try {
            synchronized (LOCK) {
                legacyActive = false;
                legacyAt = 0L;
            }
            recompute();
            Log.i(TAG, "native legacy zone clear");
            requestRender();
        } catch (Throwable t) {
            Log.w(TAG, "onLegacyClear: " + t);
        }
    }

    /** InsightsInfraNativeManager SegmentInsightUpdate callback. */
    public static void onInsightUpdate(Object update) {
        try {
            if (update == null) return;
            Class<?> uc = update.getClass();
            Method ml = method(uc, "getInfoList", mInfoList);
            if (ml == null) return;
            mInfoList = ml;
            Object listObj = ml.invoke(update);
            if (!(listObj instanceof List)) return;
            List<?> infos = (List<?>) listObj;
            for (int i = 0; i < infos.size(); i++) {
                Object info = infos.get(i);
                if (info == null) continue;
                Class<?> ic = info.getClass();
                Method mid = method(ic, "getId", mInfoId);
                Method mpos = method(ic, "getPositionRelativeToSegmentValue", mPosRel);
                Method mrem = method(ic, "getRemainingDistanceMeters", mRemain);
                if (mid != null) mInfoId = mid;
                if (mpos != null) mPosRel = mpos;
                if (mrem != null) mRemain = mrem;
                if (mid == null || mpos == null || mrem == null) continue;
                Object idObj = mid.invoke(info);
                if (idObj == null) continue;
                Method mtype = method(idObj.getClass(), "getSegmentTypeValue", mIdType);
                if (mtype == null) continue;
                mIdType = mtype;
                int type = asInt(mtype.invoke(idObj), -1);
                int pos = asInt(mpos.invoke(info), -1);
                if (type != SEGMENT_TYPE_AVG_CAMERA || pos != POSITION_WITHIN) continue;
                int remain = asInt(mrem.invoke(info), -1);
                if (remain < 0) continue;
                long segKey = idObj.toString().hashCode();
                synchronized (LOCK) {
                    if (segKey != insightSegKey || remain > insightLeftM + 150) {
                        insightSegKey = segKey;
                        insightEntryLeftM = remain;
                        Log.i(TAG, "insights entered average-speed segment, remainingM=" + remain);
                    }
                    insightLeftM = remain;
                    insightAt = SystemClock.elapsedRealtime();
                    if (insightEntryLeftM < remain) insightEntryLeftM = remain;
                }
                recompute();
                requestRender();
                return;
            }
        } catch (Throwable t) {
            Log.w(TAG, "onInsightUpdate: " + t);
        }
    }

    /** LocationSensorNativeManagerBase.updateSpeedometerJNI(ILjava/lang/String;ZIDZIZ)V at index 0. */
    public static void observeSpeedo(int speed, String units, boolean isMetric, int maxSpeedRoad, double kph,
                                     boolean hasAvgZone, int avgZone, boolean positionUnavailable) {
        try {
            boolean edge;
            synchronized (LOCK) {
                edge = (hasAvgZone != speedoHasAvg) || ((SystemClock.elapsedRealtime() - speedoAt) >= SPEEDO_STALE_MS);
                metric = isMetric;
                speedoLimitShown = maxSpeedRoad;
                speedoHasAvg = hasAvgZone;
                speedoAvgParam = avgZone;
                speedoAt = SystemClock.elapsedRealtime();
            }
            recompute();
            if (edge && (hasAvgZone || snapshot == null || !snapshot.inZone)) {
                if (hasAvgZone) {
                    Log.i(TAG, "speedometer entered avg zone: avgParam=" + avgZone
                            + " limitShown=" + maxSpeedRoad + " metric=" + isMetric + " posUnavail=" + positionUnavailable);
                }
                requestRender();
            }
        } catch (Throwable t) {
            // Speedometer JNI is hot; never log-spam or escape into Waze.
        }
    }

    /** Car pill generator entry (Context, boolean night): saves car Context before R8 clobbers p1. */
    public static void onCarPillRequest(Context context, boolean night) {
        try {
            if (context != null) carContext = context.getApplicationContext() != null
                    ? context.getApplicationContext() : context;
            carNight = night;
            carPillCalls++;
        } catch (Throwable ignored) {
        }
    }

    /**
     * Replaces the car pill bitmap holder with one of the same runtime class holding our bar
     * bitmap, only while our switch is on and the car is inside an average-speed zone. Otherwise
     * returns the exact input object unchanged. Runs on Waze's car rendering thread.
     */
    public static Object wrapCarPill(Object holder) {
        if (holder == null) return null;
        try {
            if (!defaultCarBar()) return holder;
            Snapshot s = snapshot;
            if (s == null || !s.inZone) return holder;
            if (!ForsighSettings.flag(PREF_KEY, false)) return holder;
            Context ctx = carContext;
            if (ctx == null) return holder;

            Bitmap bar = drawCarBar(ctx, carNight, s);
            Object fresh = holder.getClass().getConstructor(Bitmap.class).newInstance(bar);
            if (fresh == null) return holder;
            int n = ++carPillWraps;
            long now = SystemClock.elapsedRealtime();
            if (n == 1 || now - lastWrapLogAt > 15_000L) {
                lastWrapLogAt = now;
                Log.i(TAG, "AA pill wrapped #" + n + " holder=" + holder.getClass().getName()
                        + " size=" + bar.getWidth() + "x" + bar.getHeight());
            }
            return fresh;
        } catch (Throwable t) {
            if (carPillWraps == 0) Log.w(TAG, "wrapCarPill skipped: " + t);
            return holder;
        }
    }

    // ------------------------------------------------------------------ state + phone HUD

    private static final Runnable TICK = new Runnable() {
        @Override
        public void run() {
            try {
                recompute();
                renderPhone();
            } catch (Throwable t) {
                Log.w(TAG, "tick: " + t);
            }
            MAIN.postDelayed(this, 1000L);
        }
    };

    private static final Runnable RENDER = new Runnable() {
        @Override
        public void run() {
            try {
                renderPhone();
            } catch (Throwable t) {
                Log.w(TAG, "render: " + t);
            }
        }
    };

    private static void requestRender() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            renderPhone();
        } else {
            MAIN.removeCallbacks(RENDER);
            MAIN.postDelayed(RENDER, 150L);
        }
    }

    private static void recompute() {
        long now = SystemClock.elapsedRealtime();
        int tolPct = safeTolPct();
        int tolMin = safeTolMin();
        synchronized (LOCK) {
            boolean legFresh = legacyActive && (now - legacyAt) < LEGACY_STALE_MS;
            boolean insFresh = insightLeftM >= 0 && (now - insightAt) < INSIGHT_STALE_MS;
            boolean spFresh = (now - speedoAt) < SPEEDO_STALE_MS;
            boolean spZone = spFresh && speedoHasAvg;

            boolean inZone = legFresh || insFresh || spZone;
            int avgKmh = -1;
            if (spFresh && speedoHasAvg && speedoAvgParam >= 0) {
                avgKmh = ZoneBarLogic.avgParamToKmh(speedoAvgParam, metric);
            }
            int limitKmh = -1;
            if (spFresh && speedoLimitShown > 0) {
                limitKmh = ZoneBarLogic.shownLimitToKmh(speedoLimitShown, metric);
            } else if (legFresh && legacyRecSpeed > 0) {
                // Recommended speed in the native zone proto is km/h.
                limitKmh = legacyRecSpeed;
            }

            int leftM = -1;
            float progress = -1f;
            String source;
            if (legFresh) {
                leftM = legacyLeftM;
                progress = ZoneBarLogic.fromPercent(legacyPct);
                source = "legacy";
            } else if (insFresh) {
                leftM = insightLeftM;
                progress = ZoneBarLogic.fromRemaining(insightEntryLeftM, insightLeftM);
                source = "insights";
            } else {
                source = "speedometer";
            }
            int band = ZoneBarLogic.band(avgKmh, limitKmh, tolPct, tolMin);
            snapshot = new Snapshot(inZone, avgKmh, limitKmh, leftM, progress, band, source);
        }
    }

    private static void renderPhone() {
        Context c = app;
        Snapshot s = snapshot;
        if (c == null || s == null) return;
        boolean on = ForsighSettings.isEnabled(c, PREF_KEY, false);
        if (!on || !s.inZone) {
            if (hudShowing) {
                Hud.clear(HUD_ID);
                hudShowing = false;
            }
            return;
        }
        String unit = RadarApi.speedUnit();
        String header = s.avgKmh >= 0
                ? T.f("Avg %1$d %2$s", RadarApi.speed(s.avgKmh), unit)
                : T.t("Average-speed zone");
        String limitPart = s.limitKmh > 0
                ? T.f("limit %1$d", RadarApi.speed(s.limitKmh)) : T.t("zone");
        String leftPart = s.leftM >= 0
                ? T.f("%1$s left", RadarApi.distance(s.leftM)) : T.t("in progress");
        String body = limitPart + " · " + leftPart;
        int color = s.band == ZoneBarLogic.RED_BAND ? Hud.RED : (s.band == ZoneBarLogic.AMBER_BAND ? Hud.AMBER : Hud.GREEN);
        Hud.setProgress(HUD_ID, header + "\n" + body, color, 85, 5000L, s.progress);
        hudShowing = true;

        long now = SystemClock.elapsedRealtime();
        if (lastLoggedInZone != s.inZone || now - lastLogAt > 15_000L) {
            lastLogAt = now;
            lastLoggedInZone = true;
            Log.i(TAG, String.format(Locale.US,
                    "phone bar showing source=%s avgKmh=%d limitKmh=%d leftM=%d progress=%.2f band=%d",
                    s.source, s.avgKmh, s.limitKmh, s.leftM, s.progress, s.band));
        }
    }

    private static int safeTolPct() {
        try {
            int v = defaultTolerancePercent();
            return v < 0 ? 0 : Math.min(50, v);
        } catch (Throwable t) {
            return 6;
        }
    }

    private static int safeTolMin() {
        try {
            int v = defaultToleranceMin();
            return v < 0 ? 0 : Math.min(50, v);
        } catch (Throwable t) {
            return 6;
        }
    }

    // ------------------------------------------------------------------ car pill bitmap (ours)

    private static Bitmap drawCarBar(Context ctx, boolean night, Snapshot s) {
        float dp = ctx.getResources().getDisplayMetrics().density;
        float fontScale = ctx.getResources().getDisplayMetrics().scaledDensity;
        int w = Math.round(230 * dp);
        try {
            int id = ctx.getResources().getIdentifier("current_street_pill_aaos_width", "dimen", ctx.getPackageName());
            if (id != 0) {
                int dw = ctx.getResources().getDimensionPixelSize(id);
                if (dw > 0) w = dw;
            }
        } catch (Throwable ignored) {
        }
        w = Math.max(Math.round(180 * dp), Math.min(Math.round(340 * dp), w));
        int h = Math.round(56 * dp);

        Bitmap bm = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bm);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        RectF box = new RectF(0, 0, w, h);

        int bg = night ? 0xF2181B20 : 0xF5FFFFFF;
        int fg = night ? Color.WHITE : 0xFF1B1F24;
        int sub = night ? 0xFFB0BEC5 : 0xFF546E7A;
        int track = night ? 0x33FFFFFF : 0x1A000000;
        int accent = s.band == ZoneBarLogic.RED_BAND ? Hud.RED : (s.band == ZoneBarLogic.AMBER_BAND ? Hud.AMBER : Hud.GREEN);

        p.setColor(bg);
        canvas.drawRoundRect(box, 12 * dp, 12 * dp, p);

        // Left accent stripe
        p.setColor(accent);
        canvas.drawRect(0, 10 * dp, 4 * dp, h - 10 * dp, p);

        // Big average speed on the left
        p.setColor(fg);
        p.setTypeface(Typeface.DEFAULT_BOLD);
        p.setTextSize(24 * fontScale);
        String avgStr = s.avgKmh >= 0 ? String.valueOf(Math.round(toShown(s.avgKmh))) : "--";
        float avgX = 14 * dp;
        canvas.drawText(avgStr, avgX, 31 * dp, p);
        float avgW = p.measureText(avgStr);

        p.setTypeface(Typeface.DEFAULT);
        p.setColor(sub);
        p.setTextSize(10.5f * fontScale);
        canvas.drawText("AVG", avgX + avgW + 5 * dp, 21 * dp, p);
        canvas.drawText(RadarApi.speedUnit(), avgX + avgW + 5 * dp, 34 * dp, p);

        // Limit + remaining on the right
        float rightX = w - 12 * dp;
        p.setTextAlign(Paint.Align.RIGHT);
        p.setColor(fg);
        p.setTextSize(14 * fontScale);
        p.setTypeface(Typeface.DEFAULT_BOLD);
        String topRight = s.limitKmh > 0
                ? T.f("max %1$d", RadarApi.speed(s.limitKmh)) : T.t("Zone");
        canvas.drawText(topRight, rightX, 22 * dp, p);
        p.setTypeface(Typeface.DEFAULT);
        p.setColor(sub);
        p.setTextSize(12 * fontScale);
        String botRight = s.leftM >= 0 ? RadarApi.distance(s.leftM) : "";
        canvas.drawText(botRight, rightX, 39 * dp, p);
        p.setTextAlign(Paint.Align.LEFT);

        // Progress bar across the bottom of the pill
        float barLeft = 12 * dp;
        float barRight = w - 12 * dp;
        RectF trackRect = new RectF(barLeft, h - 9 * dp, barRight, h - 4 * dp);
        p.setColor(track);
        canvas.drawRoundRect(trackRect, 2.5f * dp, 2.5f * dp, p);
        if (s.progress >= 0f) {
            float end = barLeft + (barRight - barLeft) * ZoneBarLogic.clamp01(s.progress);
            if (end - barLeft >= 4 * dp) {
                RectF fillRect = new RectF(barLeft, h - 9 * dp, end, h - 4 * dp);
                p.setColor(accent);
                canvas.drawRoundRect(fillRect, 2.5f * dp, 2.5f * dp, p);
            }
        }
        return bm;
    }

    private static int toShown(int kmh) {
        return metric ? kmh : Math.round(kmh / 1.609344f);
    }

    private static Method method(Class<?> cls, String name, Method cached) {
        if (cached != null && cached.getDeclaringClass().isAssignableFrom(cls)) return cached;
        try {
            return cls.getMethod(name);
        } catch (Throwable t) {
            return null;
        }
    }

    private static int asInt(Object value, int fallback) {
        return value instanceof Number ? ((Number) value).intValue() : fallback;
    }
}
