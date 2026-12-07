package io.github.forsigh.waze.extension.alertdistances;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Fixed speed cameras shown over Waze the way Radarbot shows them: a card from about a
 * kilometre out with the camera's type, the driver's speed against the camera's limit, how
 * sure the position is, and the distance left.
 *
 * The data is Radarbot's country databases (public CloudFront mirror of their radars_v3 feed):
 * every byte of the file is shifted by +0x10; undoing that yields "CC;ver;date;count;xx" plus one
 * ';'-separated record per radar (id;lat;lon;type;limit;road;...). All 35 supported countries use
 * the same 25-field layout. Files are cached per country and revalidated with ETag on every start
 * (forced weekly); entering a country not loaded yet fetches it automatically, mid-drive included.
 * Cameras of two countries closer than {@link #DEDUP_M} (border overlaps) count once.
 */
public final class Radars {
    private static final String TAG = "AlertDistances";
    private static final String RB_BASE = "https://d2vll7dn69h3vz.cloudfront.net/radars_v3/radars_%s.db";
    private static final String RB_PREFIX = "rb_";
    private static final String PREFS = "alert_distances";
    private static final String KEY_ON = "radars_on";
    private static final String RB_TS = "rb_ts_";
    private static final String RB_ETAG = "rb_etag_";
    /** Never hammer a failed/unchanged country: minimum gap between attempts. */
    private static final long RB_RETRY_MS = 6L * 3600 * 1000;
    /** After this age, re-download even if the ETag still matches. */
    private static final long RB_FORCE_MS = 7L * 24 * 3600 * 1000;
    private static final int RB_MIN_RECS = 5;
    /** Two records closer than this are the same physical camera. */
    private static final double DEDUP_M = 40;
    /** A camera this far to the side of the heading line is on another road. */
    private static final double LATERAL_M = 45;
    /** Half-angle of the "ahead" cone. */
    private static final double CONE_DEG = 30;

    /**
     * Coarse country bounding boxes (minLat maxLat minLon maxLon), '|' separated.
     * Deliberately rough and allowed to overlap: a fix may match several, each match is
     * simply fetched if not cached yet. Facts, not borders art.
     */
    private static final String[] BOXES = {
            "fr 41.0 51.3 -5.2 9.6", "be 49.4 51.6 2.5 6.5", "lu 49.4 50.2 5.7 6.6",
            "de 47.2 55.1 5.8 15.1", "ch 45.8 47.9 5.9 10.5", "at 46.3 49.1 9.5 17.2",
            "it 36.6 47.1 6.7 18.6", "es 35.9 43.8 -9.3 3.4", "pt 36.9 42.2 -9.6 -6.1",
            "gb 49.8 59.5 -8.2 1.8", "ie 51.4 55.5 -10.5 -5.9", "no 57.9 71.2 4.9 31.2",
            "se 55.3 69.1 11.1 24.2", "fi 59.7 70.1 19.5 31.6", "is 63.3 66.6 -22.8 -13.4",
            "dk 54.5 57.8 8.0 15.2", "nl 50.7 53.6 3.3 7.3", "pl 48.9 54.9 14.0 24.2",
            "cz 48.5 51.1 12.0 18.9", "sk 47.7 49.7 16.8 22.6", "hu 45.7 48.6 16.1 22.9",
            "si 45.4 46.9 13.3 16.6", "hr 42.4 46.6 13.4 19.5", "ba 42.5 45.3 15.7 19.7",
            "rs 42.2 46.2 18.8 23.0", "me 41.8 43.6 18.4 19.9", "mk 40.8 42.4 20.4 23.1",
            "al 39.6 42.7 19.2 21.1", "gr 34.8 41.8 19.3 26.7", "ad 42.4 42.7 1.4 1.8",
            "ca 41.6 70.0 -125.0 -52.5", "us 24.2 49.5 -125.0 -66.8", "mx 14.5 32.7 -117.1 -86.7",
            "au -43.7 -10.6 112.9 153.7", "nz -47.3 -34.3 166.3 178.9", "kr 33.1 38.7 125.8 129.6",
            "hk 22.1 22.6 113.8 114.5", "tw 21.8 25.4 119.4 122.1", "th 5.6 20.5 97.3 105.7",
            "vn 8.2 23.4 102.1 110.0", "my 0.8 7.4 99.6 119.4", "id -11.0 6.1 94.9 141.1",
            "ee 57.5 59.7 21.7 28.3", "lt 53.9 56.5 20.9 26.9", "lv 55.6 58.1 20.9 28.3",
            "tr 35.8 42.2 25.6 44.9",
    };

    private static final Object LOCK = new Object();
    private static boolean started;
    /** Cameras: lat, lon (1e-6 deg), limit (0 = none), type index, precise (1/0). */
    private static int[][] cams = new int[0][];
    /** Grid of 0.05 deg cells: key -> camera indexes. */
    private static HashMap<Long, List<Integer>> grid = new HashMap<>();

    /** Per-country working sets, kept so a late arrival can rebuild the merged view. */
    private static final HashMap<String, List<int[]>> rbRows = new HashMap<>();
    private static final Set<String> rbFetching = new LinkedHashSet<>();
    private static final HashMap<String, Long> rbLastTry = new HashMap<>();

    /** Radarbot's camera type letters; a record's type is its index here (-1: unknown). */
    static final String[] TYPES = {
            "F", "S", "FT", "SC", "ME", "R", "TT", "C", "AR", "U", "IU", "TC", "PN", "CC",
    };

    private Radars() {
    }

    // region setting

    static boolean enabled(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ON, true);
    }

    static void setEnabled(Context context, boolean on) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ON, on).apply();
        if (!on) {
            MAIN.post(() -> {
                hide();
                unlisten();
            });
        }
    }

    // endregion

    /** Starts once per process: data, location and the card. Safe to call again. */
    static void start(Context context) {
        synchronized (LOCK) {
            if (started || context == null) {
                return;
            }
            started = true;
        }
        Context app = context.getApplicationContext();
        new Thread(() -> loadData(app), "Radars").start();
        MAIN.post(() -> {
            try {
                ((Application) app).registerActivityLifecycleCallbacks(LIFECYCLE);
                Activity up = foreground(); // Waze's screen is usually up before its config sync
                if (up != null) LIFECYCLE.onActivityResumed(up);
            } catch (Throwable t) {
                Log.w(TAG, "radars off", t);
            }
        });
    }

    // region data loading

    private static void loadData(Context context) {
        loadRbCache(context);
        revalidateRb(context);
    }

    /** Never buffer more than this many bytes from any feed (files are <2 MB in practice). */
    private static final int MAX_DOWNLOAD = 32 * 1024 * 1024;

    private static byte[] read(InputStream in) throws java.io.IOException {
        try (InputStream s = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            for (int n; (n = s.read(buf)) > 0; ) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    /** Like read(), but gives up (returns null) past {@link #MAX_DOWNLOAD} bytes. */
    private static byte[] readCapped(InputStream in) throws java.io.IOException {
        try (InputStream s = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(1 << 20);
            byte[] buf = new byte[16384];
            int total = 0;
            for (int n; (n = s.read(buf)) > 0; ) {
                total += n;
                if (total > MAX_DOWNLOAD) {
                    return null;
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    // endregion

    // region radarbot feed

    private static File rbCacheDir(Context context) {
        return context.getFilesDir();
    }

    /** Reads every country file cached by an earlier download. */
    private static void loadRbCache(Context context) {
        File[] files = rbCacheDir(context).listFiles();
        for (File f : files == null ? new File[0] : files) {
            String n = f.getName();
            if (!n.startsWith(RB_PREFIX) || !n.endsWith(".txt") || f.length() == 0) continue;
            String cc = n.substring(RB_PREFIX.length(), n.length() - 4).toLowerCase(Locale.ROOT);
            if (!cc.matches("[a-z]{2}")) continue;
            try {
                List<int[]> rows = new ArrayList<>();
                if (parseRb(new String(read(new java.io.FileInputStream(f)), StandardCharsets.UTF_8), cc, rows)) {
                    synchronized (LOCK) {
                        rbRows.put(cc, rows);
                    }
                    Log.i(TAG, "radars: rb " + cc + " cached, " + rows.size());
                }
            } catch (Throwable t) {
                Log.w(TAG, "radars: rb cache unreadable " + cc + ": " + t);
            }
        }
        boolean any;
        synchronized (LOCK) {
            any = !rbRows.isEmpty();
        }
        if (any) rebuild();
    }

    /** Conditional refresh of everything cached; forced full download past a week. */
    private static void revalidateRb(final Context context) {
        final SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        final long now = System.currentTimeMillis();
        List<String> cached;
        synchronized (LOCK) {
            cached = new ArrayList<>(rbRows.keySet());
        }
        for (final String cc : cached) {
            long ts = prefs.getLong(RB_TS + cc, 0);
            boolean force = now - ts > RB_FORCE_MS;
            if (!force && now - ts < RB_RETRY_MS && ts > 0) {
                continue; // tried recently, leave it alone this start
            }
            new Thread(() -> fetchRb(context, cc, false), "RbRefresh-" + cc).start();
        }
    }

    /**
     * Fetch one country: ETag-conditional GET, -0x10 decode, sanity check, cache, merge.
     * Called from revalidation and from the on-fix country hook.
     */
    private static void fetchRb(final Context context, final String cc, boolean forceGet) {
        synchronized (rbFetching) {
            if (!rbFetching.add(cc)) return;
        }
        try {
            String url = String.format(RB_BASE, cc);
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(45000);
            c.setInstanceFollowRedirects(true);
            SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String etag = prefs.getString(RB_ETAG + cc, null);
            boolean cond = !forceGet && etag != null;
            if (cond) c.setRequestProperty("If-None-Match", etag);
            int code = c.getResponseCode();
            if (code == HttpURLConnection.HTTP_NOT_MODIFIED) {
                prefs.edit().putLong(RB_TS + cc, System.currentTimeMillis()).apply();
                Log.i(TAG, "radars: rb " + cc + " unchanged (304)");
                return;
            }
            if (code != HttpURLConnection.HTTP_OK) {
                Log.w(TAG, "radars: rb " + cc + " HTTP " + code);
                return;
            }
            String serverEtag = c.getHeaderField("ETag");
            byte[] raw = readCapped(c.getInputStream());
            if (raw == null) {
                Log.w(TAG, "radars: rb " + cc + " response over " + MAX_DOWNLOAD + " bytes, skipped");
                return;
            }
            byte[] dec = new byte[raw.length];
            for (int i = 0; i < raw.length; i++) {
                dec[i] = (byte) ((raw[i] - 0x10) & 0xFF);
            }
            String text = new String(dec, StandardCharsets.UTF_8);
            List<int[]> rows = new ArrayList<>();
            if (!parseRb(text, cc, rows)) {
                Log.w(TAG, "radars: rb " + cc + " rejected (" + rows.size() + " usable rows)");
                return;
            }
            File cache = new File(rbCacheDir(context), RB_PREFIX + cc + ".txt");
            File tmp = new File(cache.getPath() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(text.getBytes(StandardCharsets.UTF_8));
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.renameTo(cache);
            SharedPreferences.Editor pe = prefs.edit()
                    .putLong(RB_TS + cc, System.currentTimeMillis());
            if (serverEtag != null) pe.putString(RB_ETAG + cc, serverEtag);
            pe.apply();
            synchronized (LOCK) {
                rbRows.put(cc, rows);
            }
            rebuild();
            Log.i(TAG, "radars: rb " + cc + " updated, " + rows.size() + " rows"
                    + (serverEtag != null ? " etag=" + serverEtag : ""));
        } catch (Throwable t) {
            Log.w(TAG, "radars: rb " + cc + " fetch failed: " + t);
        } finally {
            synchronized (rbLastTry) {
                rbLastTry.put(cc, System.currentTimeMillis());
            }
            synchronized (rbFetching) {
                rbFetching.remove(cc);
            }
        }
    }

    /** Countries whose coarse box contains the point. */
    private static List<String> countryAt(double lat, double lon) {
        List<String> out = new ArrayList<>(2);
        for (String box : BOXES) {
            String[] p = box.split(" ");
            if (p.length != 5) continue;
            double minLa = Double.parseDouble(p[1]), maxLa = Double.parseDouble(p[2]);
            double minLo = Double.parseDouble(p[3]), maxLo = Double.parseDouble(p[4]);
            if (lat >= minLa && lat <= maxLa && lon >= minLo && lon <= maxLo) {
                out.add(p[0]);
            }
        }
        return out;
    }

    /** On-fix hook: keep every country the driver is in (or heading through) loaded. */
    private static void ensureCountryLoaded(Context context, double lat, double lon) {
        List<String> ccs = countryAt(lat, lon);
        long now = System.currentTimeMillis();
        for (String cc : ccs) {
            boolean have;
            synchronized (LOCK) {
                have = rbRows.containsKey(cc);
            }
            if (have) continue;
            synchronized (rbFetching) {
                if (rbFetching.contains(cc)) continue;
            }
            Long last;
            synchronized (rbLastTry) {
                last = rbLastTry.get(cc);
            }
            if (last != null && now - last < RB_RETRY_MS) continue;
            final String fcc = cc;
            new Thread(() -> fetchRb(context, fcc, false), "RbFetch-" + fcc).start();
        }
    }

    /**
     * Radarbot record layout: id;lat;lon;typeLetter;limit;road;f6..f24 (25 fields).
     * Header line: CC;version;date;count;flag. Accepts the file only when the header
     * country matches and enough well-formed rows were read.
     */
    private static boolean parseRb(String text, String cc, List<int[]> out) {
        String[] lines = text.split("\n");
        if (lines.length < 2) return false;
        String[] head = lines[0].split(";");
        if (head.length < 4 || !head[0].trim().equalsIgnoreCase(cc)) return false;
        int ok = 0;
        for (int n = 1; n < lines.length; n++) {
            String l = lines[n];
            if (l.isEmpty()) continue;
            String[] f = l.split(";", -1);
            if (f.length < 6) continue;
            try {
                double la = Double.parseDouble(f[1].trim());
                double lo = Double.parseDouble(f[2].trim());
                if (la < -90 || la > 90 || lo < -180 || lo > 180) continue;
                int limit = 0;
                String lim = f[4].trim();
                if (lim.matches("\\d{1,3}")) {
                    int v = Integer.parseInt(lim);
                    // Great Britain and the United States store limits in miles per hour (the US
                    // file is full of 25/35/45/55); every other country, Ireland and Canada
                    // included, stores km/h like the cards' internal unit.
                    if (("gb".equals(cc) || "us".equals(cc)) && v > 0) {
                        v = (int) Math.round(v * 1.60934);
                    }
                    if (v > 0 && v <= 200) limit = v;
                }
                int t = -1;
                String ty = f[3].trim();
                for (int k = 0; k < TYPES.length; k++) {
                    if (TYPES[k].equals(ty)) { t = k; break; }
                }
                int decimals = Math.min(decimals(f[1].trim()), decimals(f[2].trim()));
                out.add(new int[] {(int) Math.round(la * 1e6), (int) Math.round(lo * 1e6),
                        limit, t, decimals >= 4 ? 1 : 0});
                ok++;
            } catch (NumberFormatException ignored) {
            }
        }
        return ok >= RB_MIN_RECS;
    }

    // endregion

    private static int decimals(String s) {
        int dot = s.indexOf('.');
        return dot < 0 ? 0 : s.length() - dot - 1;
    }

    private static long cell(double lat, double lon) {
        return ((long) Math.floor(lat * 20) << 32) ^ (long) (Math.floor(lon * 20) + 100000);
    }

    /**
     * The merged view of every loaded country, deduplicated by position: a camera listed by two
     * countries (border overlaps) counts once, the first record keeping its spot and taking a limit,
     * type or precision only the other one has.
     */
    private static void rebuild() {
        HashMap<String, List<int[]>> rb;
        synchronized (LOCK) {
            rb = new HashMap<>(rbRows);
        }
        List<int[]> merged = new ArrayList<>(4096);
        HashMap<Long, List<Integer>> index = new HashMap<>();
        int duplicates = 0;
        for (List<int[]> rows : rb.values()) {
            for (int[] r : rows) {
                double la = r[0] / 1e6, lo = r[1] / 1e6;
                int best = -1;
                double bestD = Double.MAX_VALUE;
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        List<Integer> ids = index.get(cell(la + dy * 0.05, lo + dx * 0.05));
                        if (ids == null) continue;
                        for (int id : ids) {
                            int[] m = merged.get(id);
                            double d = meters(la, lo, m[0] / 1e6, m[1] / 1e6);
                            if (d < bestD) { bestD = d; best = id; }
                        }
                    }
                }
                if (best >= 0 && bestD <= DEDUP_M) {
                    int[] m = merged.get(best);
                    if (m[2] == 0 && r[2] > 0) m[2] = r[2];
                    if (m[3] < 0 && r[3] >= 0) m[3] = r[3];
                    if (m[4] == 0) m[4] = r[4];
                    duplicates++;
                    continue;
                }
                merged.add(r.clone());
                index.computeIfAbsent(cell(la, lo), k -> new ArrayList<>()).add(merged.size() - 1);
            }
        }
        synchronized (LOCK) {
            cams = merged.toArray(new int[0][]);
            grid = index;
        }
        Log.i(TAG, "radars: merged total=" + merged.size() + " duplicates=" + duplicates
                + " countries=" + rb.keySet());
    }

    private static double meters(double la1, double lo1, double la2, double lo2) {
        float[] out = new float[2];
        Location.distanceBetween(la1, lo1, la2, lo2, out);
        return out[0];
    }

    // endregion

    // region tracking

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile Location last;
    private static int[] active;
    private static int activeBest;

    private static LocationListener listener;

    /**
     * GPS fixes only while a Waze screen is up and cameras are on: off screen there is no card, and
     * Waze itself stops its GPS about a minute after going to the background.
     */
    @SuppressLint("MissingPermission")
    private static void listen(Context context) {
        if (listener != null) return;
        LocationManager lm = (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
        listener = new LocationListener() {
            @Override
            public void onLocationChanged(Location location) {
                onFix(location);
            }

            @Override
            public void onStatusChanged(String provider, int status, Bundle extras) {
            }

            @Override
            public void onProviderEnabled(String provider) {
            }

            @Override
            public void onProviderDisabled(String provider) {
            }
        };
        // One provider only: registering on gps AND fused makes the two streams interleave and
        // `last` flip between them (caught on device: cards computed at the wrong position while
        // a mock ran on the gps test provider). Prefer the real/mock gps provider; fall back to
        // fused only when gps is absent.
        String p = null;
        java.util.List<String> all = lm.getAllProviders();
        for (String cand : new String[]{LocationManager.GPS_PROVIDER, "fused"}) {
            if (all.contains(cand)) {
                p = cand;
                break;
            }
        }
        if (p == null) {
            Log.w(TAG, "radars: no location provider");
            return;
        }
        try {
            lm.requestLocationUpdates(p, 1000, 0, listener, Looper.getMainLooper());
        } catch (Throwable t) {
            Log.w(TAG, "radars: no " + p + " updates: " + t);
        }
    }

    private static void unlisten() {
        Context context = AlertDistances.appContext();
        try {
            if (context != null) {
                ((LocationManager) context.getSystemService(Context.LOCATION_SERVICE)).removeUpdates(listener);
            }
        } catch (Throwable t) {
            Log.w(TAG, "radars: " + t);
        }
        listener = null;
        last = null;
    }

    /** The card comes up this far from the camera, whatever its type or limit. */
    private static final int WARN_M = 1000;

    // --- stability layer (field report 2026-12-06: cards flickered on real GPS) ---
    /** Fixes worse than this never drive a card decision; the current card freezes instead. */
    private static final float MAX_ACC_M = 60f;
    /** Fixes older than this are echoes, not news — freeze rather than act on them. */
    private static final long MAX_FIX_AGE_MS = 10_000L;
    /** Shown radar survives until clearly left behind: entry WARN_M, exit this band. */
    private static final int WARN_EXIT_M = 1300;
    /** Consecutive silent fixes before a card is cleared (urban GPS bounce debounce). */
    private static final int MISS_STRIKES = 4;
    private static int missStrikes;

    private static long countryCheckAt;

    private static void onFix(Location fix) {
        Location prev = last;
        if (prev != null && fix.getTime() <= prev.getTime()) return; // two providers: keep the newest
        last = fix;
        Context context = AlertDistances.appContext();
        if (context == null || !enabled(context)) return;
        // country watch: at most every 30 s, whichever way the driver moves
        long now = System.currentTimeMillis();
        // Stability gate: garbage or stale GPS freezes the current decision instead of
        // flickering cards in and out (accuracy bounce near thresholds was the flicker).
        if (fix.hasAccuracy() && fix.getAccuracy() > MAX_ACC_M) return;
        if (now - fix.getTime() > MAX_FIX_AGE_MS) return;
        if (now - countryCheckAt > 30000) {
            countryCheckAt = now;
            try {
                ensureCountryLoaded(context, fix.getLatitude(), fix.getLongitude());
            } catch (Throwable ignored) {
            }
        }
        float bearing;
        if (fix.hasBearing() && fix.getSpeed() > 2) {
            bearing = fix.getBearing();
        } else if (prev != null && prev.distanceTo(fix) > 5) {
            bearing = prev.bearingTo(fix);
        } else {
            return;
        }
        float speed = fix.hasSpeed() ? fix.getSpeed() : 0;
        int[] best = null;
        int bestDist = Integer.MAX_VALUE;
        int[][] list;
        HashMap<Long, List<Integer>> g;
        synchronized (LOCK) {
            list = cams;
            g = grid;
        }
        double lat = fix.getLatitude(), lon = fix.getLongitude();
        float[] out = new float[2];
        for (int dy = -1; dy <= 1; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                List<Integer> idx = g.get(cell(lat + dy * 0.05, lon + dx * 0.05));
                if (idx == null) continue;
                for (int i : idx) {
                    int[] c = list[i];
                    Location.distanceBetween(lat, lon, c[0] / 1e6, c[1] / 1e6, out);
                    double d = out[0];
                    if (d > WARN_M || d >= bestDist) continue;
                    double off = Math.abs(((out[1] - bearing) % 360 + 540) % 360 - 180);
                    // ahead and on this road: inside the cone, close to the heading line
                    // the road bends: far away the camera may sit further off the heading line
                    double lateral = Math.max(LATERAL_M, d * 0.1);
                    if (off > CONE_DEG || d * Math.sin(Math.toRadians(off)) > lateral) continue;
                    best = c;
                    bestDist = (int) d;
                }
            }
        }
        // Hysteresis: the shown camera survives GPS jitter until it is clearly passed
        // (well behind, > 120° off) or clearly left behind (beyond the exit band) —
        // not on a single bad fix. The old +30 m margin made cards blink city-wide.
        if (active != null && best != active) {
            Location.distanceBetween(lat, lon, active[0] / 1e6, active[1] / 1e6, out);
            double off = Math.abs(((out[1] - bearing) % 360 + 540) % 360 - 180);
            if (off <= 120 && out[0] <= WARN_EXIT_M) {
                best = active;
                bestDist = (int) out[0];
            }
        }
        if (best == null) {
            // Debounce: four consecutive silent fixes before clearing the card, so a
            // single bounced fix never rips an alert off the screen.
            if (missStrikes++ >= MISS_STRIKES) {
                missStrikes = 0;
                hide();
            }
            return;
        }
        missStrikes = 0;
        boolean fresh = best != active;
        active = best;
        activeBest = Math.min(fresh ? bestDist : activeBest, bestDist);
        show(best, bestDist, speed, WARN_M, fresh);
    }

    // endregion

    // region card

    private static Activity resumed;
    private static Card card;
    private static ToneGenerator tone;

    private static final Application.ActivityLifecycleCallbacks LIFECYCLE = new Application.ActivityLifecycleCallbacks() {
        @Override
        public void onActivityResumed(Activity activity) {
            resumed = activity;
            Context context = activity.getApplicationContext();
            if (!activity.getClass().getName().contains("AlertDistancesActivity") && enabled(context)) {
                listen(context);
            }
        }

        @Override
        public void onActivityPaused(Activity activity) {
            if (resumed == activity) {
                hide();
                unlisten();
                resumed = null;
            }
        }

        @Override
        public void onActivityCreated(Activity a, Bundle b) {
        }

        @Override
        public void onActivityStarted(Activity a) {
        }

        @Override
        public void onActivityStopped(Activity a) {
        }

        @Override
        public void onActivitySaveInstanceState(Activity a, Bundle b) {
        }

        @Override
        public void onActivityDestroyed(Activity a) {
        }
    };

    /** The overlay card attached to Waze's window, or null when it cannot be shown now. */
    private static Card ensureCard() {
        Activity activity = resumed;
        if (activity == null) {
            activity = resumed = foreground(); // started after Waze's screen was already up
        }
        if (activity == null || activity.getClass().getName().contains("AlertDistancesActivity")) return null;
        // the window's own frame: Waze's content view does not honour a child's size or gravity
        View decor = activity.getWindow() == null ? null : activity.getWindow().getDecorView();
        if (!(decor instanceof FrameLayout)) return null;
        FrameLayout root = (FrameLayout) decor;
        if (card == null || card.getParent() != root) {
            hide();
            card = new Card(activity);
            float dp = activity.getResources().getDisplayMetrics().density;
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams((int) (300 * dp), (int) (196 * dp),
                    Gravity.TOP | Gravity.CENTER_HORIZONTAL);
            android.view.WindowInsets insets = root.getRootWindowInsets();
            lp.topMargin = (insets == null ? 0 : insets.getSystemWindowInsetTop()) + (int) (8 * dp);
            root.addView(card, lp);
        }
        return card;
    }

    private static void show(int[] cam, int distance, float speedMs, int warn, boolean fresh) {
        Card c = ensureCard();
        if (c == null) return;
        c.update(cam, distance, Math.round(speedMs * 3.6f), warn);
        if (fresh) {
            // Verbose on purpose: invisible to normal logcat reads, kept for field diagnostics.
            Log.v(TAG, "card: type=" + cam[3] + " (" + title(cam[3]) + ") dist=" + distance
                    + "m limit=" + cam[2] + " speedKmh=" + Math.round(speedMs * 3.6f));
            beep();
        }
    }

    /** The activity on screen, from the process's activity records (resumed and not paused). */
    private static Activity foreground() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread = at.getMethod("currentActivityThread").invoke(null);
            java.lang.reflect.Field f = at.getDeclaredField("mActivities");
            f.setAccessible(true);
            for (Object record : ((java.util.Map<?, ?>) f.get(thread)).values()) {
                java.lang.reflect.Field paused = record.getClass().getDeclaredField("paused");
                paused.setAccessible(true);
                if (paused.getBoolean(record)) continue;
                java.lang.reflect.Field act = record.getClass().getDeclaredField("activity");
                act.setAccessible(true);
                return (Activity) act.get(record);
            }
        } catch (Throwable t) {
            Log.w(TAG, "radars: no foreground activity: " + t);
        }
        return null;
    }

    private static void hide() {
        active = null;
        missStrikes = 0;
        if (card != null && card.getParent() instanceof ViewGroup) {
            ((ViewGroup) card.getParent()).removeView(card);
        }
        card = null;
    }

    private static void beep() {
        try {
            if (tone == null) tone = new ToneGenerator(AudioManager.STREAM_NOTIFICATION, 90);
            tone.startTone(ToneGenerator.TONE_PROP_BEEP2, 400);
        } catch (Throwable ignored) {
        }
    }

    private static String title(int type) {
        return Texts.cameraTitle(type < 0 || type >= TYPES.length ? null : TYPES[type]);
    }

    /** Hand-drawn overlay card: the camera type, speed against limit, reliability, distance left. */
    private static final class Card extends View {
        /**
         * Draws [text] centred (or from x for LEFT) on one line within [maxWidth]: the size shrinks down
         * to 60%, then the end is cut with an ellipsis. Every language fits the card.
         */
        private void drawFit(Canvas c, String text, float x, float y, float maxWidth, float size) {
            p.setTextSize(size);
            float width = p.measureText(text);
            if (width > maxWidth) {
                p.setTextSize(Math.max(size * 0.6f, size * maxWidth / width));
                if (p.measureText(text) > maxWidth) {
                    int end = p.breakText(text, true, maxWidth - p.measureText("…"), null);
                    text = text.substring(0, Math.max(0, end)) + "…";
                }
            }
            c.drawText(text, x, y, p);
        }

        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final float dp;
        private int[] cam;
        private int distance, speed, warn;

        Card(Context c) {
            super(c);
            dp = c.getResources().getDisplayMetrics().density;
            setElevation(12 * dp);
        }

        void update(int[] cam, int distance, int speed, int warn) {
            this.cam = cam;
            this.distance = distance;
            this.speed = speed;
            this.warn = warn;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            if (cam == null) {
                return;
            }
            float w = getWidth(), h = getHeight();
            float inner = w - 28 * dp;
            int limit = cam[2];
            int shownSpeed = speed;
            boolean over = limit > 0 && shownSpeed > limit;
            // panel
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xF00B0B0D);
            r.set(0, 0, w, h);
            c.drawRoundRect(r, 18 * dp, 18 * dp, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(1 * dp);
            p.setColor(0x55FFFFFF);
            c.drawRoundRect(r, 18 * dp, 18 * dp, p);
            // title + source line
            String titleText = title(cam[3]);
            String sourceText = Texts.sourceRadarbot();
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.WHITE);
            p.setTextAlign(Paint.Align.CENTER);
            p.setTypeface(Typeface.DEFAULT_BOLD);
            drawFit(c, titleText, w / 2, 30 * dp, inner, 20 * dp);
            p.setTypeface(Typeface.DEFAULT);
            p.setColor(0xFFCCCCCC);
            drawFit(c, sourceText, w / 2, 48 * dp, inner, 12 * dp);
            {
                // capsule behind dial and sign, red when over the limit
                float cy = 92 * dp, rad = 32 * dp;
                r.set(w / 2 - 78 * dp, cy - 30 * dp, w / 2 + 70 * dp, cy + 30 * dp);
                p.setColor(over ? 0xFF8E0E0E : 0xFF2A2A2E);
                c.drawRoundRect(r, 30 * dp, 30 * dp, p);
                // speed dial: the car's speed
                float dx = w / 2 - 46 * dp;
                p.setColor(0xFF111114);
                c.drawCircle(dx, cy, rad, p);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(4 * dp);
                p.setColor(0xFF3A3A3E);
                c.drawCircle(dx, cy, rad - 2 * dp, p);
                p.setColor(over ? 0xFFE53935 : 0xFF2E7DFF);
                r.set(dx - rad + 2 * dp, cy - rad + 2 * dp, dx + rad - 2 * dp, cy + rad - 2 * dp);
                float dialFrac = shownSpeed < 0 ? 0f : Math.min(1f, shownSpeed / 150f);
                c.drawArc(r, 135, 270f * dialFrac, false, p);
                p.setStyle(Paint.Style.FILL);
                p.setColor(Color.WHITE);
                p.setTypeface(Typeface.DEFAULT_BOLD);
                p.setTextSize(24 * dp);
                c.drawText(shownSpeed < 0 ? "—" : String.valueOf(Texts.speed(shownSpeed)), dx, cy + 6 * dp, p);
                p.setTypeface(Typeface.DEFAULT);
                drawFit(c, Texts.speedUnit(), dx, cy + 18 * dp, 2 * rad - 10 * dp, 9 * dp);
                // limit sign with a camera badge
                float sx = w / 2 + 40 * dp, sr = 24 * dp;
                p.setColor(0xFFD32F2F);
                c.drawCircle(sx, cy, sr, p);
                p.setColor(Color.WHITE);
                c.drawCircle(sx, cy, sr - 5 * dp, p);
                p.setColor(Color.BLACK);
                p.setTypeface(Typeface.DEFAULT_BOLD);
                int shownLimit = Texts.speed(limit);
                p.setTextSize(shownLimit >= 100 ? 15 * dp : 18 * dp);
                c.drawText(limit > 0 ? String.valueOf(shownLimit) : "!", sx, cy + 6 * dp, p);
                p.setColor(0xFFFFB300);
                r.set(sx + 10 * dp, cy - sr - 2 * dp, sx + 26 * dp, cy - sr + 12 * dp);
                c.drawRoundRect(r, 3 * dp, 3 * dp, p);
                p.setColor(Color.BLACK);
                c.drawCircle(sx + 18 * dp, cy - sr + 5 * dp, 3.5f * dp, p);
            }
            {
                // reliability: how precisely the record places the camera (decimals of its position)
                boolean precise = cam[4] == 1;
                p.setTypeface(Typeface.DEFAULT);
                p.setTextSize(13 * dp);
                p.setColor(Color.WHITE);
                p.setTextAlign(Paint.Align.LEFT);
                String rel = Texts.reliability(precise);
                float dotsWidth = 64 * dp;
                float tw = Math.min(p.measureText(rel), inner - dotsWidth);
                float x0 = w / 2 - (tw + dotsWidth) / 2;
                drawFit(c, rel, x0, 146 * dp, tw, 13 * dp);
                int[] dots = {0xFFE53935, 0xFFFF6E40, 0xFFFFB300, 0xFF00E676};
                int lit = precise ? 4 : 2;
                for (int i = 0; i < 4; i++) {
                    p.setColor(i < lit ? dots[i] : 0xFF333333);
                    c.drawCircle(x0 + tw + 12 * dp + i * 15 * dp, 141 * dp, 5.5f * dp, p);
                }
            }
            // bottom bar: fills as the camera nears
            float bx = 14 * dp, by = 158 * dp, bw = w - 28 * dp, bh = 26 * dp;
            r.set(bx, by, bx + bw, by + bh);
            p.setColor(0xFF2A2A2E);
            c.drawRoundRect(r, bh / 2, bh / 2, p);
            float f = warn <= 0 ? 1 : Math.max(0.08f, Math.min(1f, 1f - distance / (float) warn));
            r.set(bx, by, bx + bw * f, by + bh);
            p.setColor(0xFF1E3BFF);
            c.drawRoundRect(r, bh / 2, bh / 2, p);
            p.setColor(Color.WHITE);
            p.setTextAlign(Paint.Align.CENTER);
            p.setTypeface(Typeface.DEFAULT_BOLD);
            drawFit(c, Texts.distance(distance), w / 2, by + bh / 2 + 5 * dp, bw - 16 * dp, 14 * dp);
        }
    }

    // endregion
}
