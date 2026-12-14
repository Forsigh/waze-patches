package io.github.forsigh.waze.extension.audioapps.drive;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.location.Location;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import io.github.forsigh.waze.extension.audioapps.radars.RadarApi;
import io.github.forsigh.waze.extension.audioapps.radars.RouteTracker;

/**
 * Several stops on one Waze trip.
 *
 * <p>Waze guides to one stop at a time (one native waypoint, then the destination). The assistant
 * keeps the other stops in a queue and hands the next one to Waze as soon as Waze reports its stop
 * done, so the driver stays on a single trip to the same destination:
 *
 * <ul>
 *   <li>Adding a stop the Waze way (search, "Add a stop", the stop categories, Android Auto) while
 *   Waze already has one puts the new place in the queue instead of replacing Waze's stop; the
 *   queue keeps the shortest order (cheapest insertion, straight-line distances).</li>
 *   <li>{@code onWaypointPositionChangedJNI} tells when Waze's stop is reached or removed: the next
 *   queued stop becomes Waze's stop. A car that stopped next to the stop and drove off also counts,
 *   in case Waze says nothing.</li>
 *   <li>A trip planned in {@link StopsActivity} starts as one drive to its last stop with the others
 *   chained in front of it (or, during a drive, in front of the current destination).</li>
 * </ul>
 *
 * <p>The planned list ({@link DriveConfig#STOPS}) and the live queue ({@link DriveConfig#STOPS_QUEUE})
 * are separate, so a plan made before leaving never mixes with the stops of another drive.
 */
public final class Stops {
    static final int NEAR_M = 120;
    static final int LEFT_M = 400;
    private static final long PUSH_DELAY_MS = 4000;
    private static final long NAV_START_DELAY_MS = 3000;
    /** Waze opens a waze:// link on its own pace (screen, route): its drive start may come late. */
    private static final long FALLBACK_GRACE_MS = 15_000;
    private static final long TRIP_START_GRACE_MS = 15_000;
    /** A stop goes before Waze's current stop only when that saves this much driving. */
    static final double REPLACE_GAIN_M = 1000;
    private static final String WIDGET_TAG = "forsigh_stops_bar";
    private static final String WAYPOINT_POSITION = "com.waze.jni.protos.navigate.WaypointPosition";

    static final class Stop {
        String name;
        double lat, lon;

        Stop(String name, double lat, double lon) {
            this.name = name;
            this.lat = lat;
            this.lon = lon;
        }
    }

    /** Planned before leaving, edited in {@link StopsActivity}. */
    private static final List<Stop> PLAN = new ArrayList<>();
    /** Stops of the current drive not handed to Waze yet, in visiting order. */
    private static final List<Stop> QUEUE = new ArrayList<>();
    private static boolean restored;

    /** The stop Waze guides to now (its native waypoint), or null. Main thread writes. */
    private static volatile Stop current;
    private static volatile boolean nearCurrent;
    private static volatile boolean navigating;
    private static volatile boolean navKnown;
    private static long ownFallbackAt = -FALLBACK_GRACE_MS;
    private static long ownTripStartAt = -TRIP_START_GRACE_MS;
    private static final long SETTLE_MS = 5000;
    private static volatile long pushedAt = -SETTLE_MS;

    /** Places picked in Waze lately, to name Waze's stop when it reports only a position. */
    private static final List<Stop> RECENT = new ArrayList<>();

    /** Candidate stop captured when Waze checks whether a waypoint can be added. */
    private static volatile Stop pendingCandidate;
    private static volatile long pendingAt;

    private static WeakReference<LinearLayout> widget;
    private static Method parseWaypoint, hasPosition, getPosition, getLat, getLon;

    private Stops() {
    }

    // region storage

    static synchronized void restore() {
        restored = true;
        read(DriveConfig.STOPS, PLAN);
        read(DriveConfig.STOPS_QUEUE, QUEUE);
        refreshMap();
    }

    private static void read(String key, List<Stop> into) {
        into.clear();
        try {
            String json = DriveConfig.text(key);
            JSONArray a = new JSONArray(json.isEmpty() ? "[]" : json);
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                into.add(new Stop(o.optString("n"), o.optDouble("la"), o.optDouble("lo")));
            }
        } catch (Throwable ignored) {
        }
    }

    private static void write(String key, List<Stop> stops) {
        JSONArray a = new JSONArray();
        try {
            for (Stop s : stops) a.put(new JSONObject().put("n", s.name).put("la", s.lat).put("lo", s.lon));
        } catch (Throwable ignored) {
        }
        DriveConfig.set(key, a.toString());
    }

    private static void ensure() {
        if (!restored) restore();
    }

    /** The planned stops (copy). */
    static synchronized List<Stop> plan() {
        ensure();
        return new ArrayList<>(PLAN);
    }

    static synchronized void savePlan(List<Stop> stops) {
        ensure();
        PLAN.clear();
        PLAN.addAll(stops);
        write(DriveConfig.STOPS, PLAN);
        refreshMap();
    }

    /** The stops still to come after Waze's current stop (copy). */
    static synchronized List<Stop> queue() {
        ensure();
        return new ArrayList<>(QUEUE);
    }

    static synchronized void saveQueue(List<Stop> stops) {
        ensure();
        QUEUE.clear();
        QUEUE.addAll(stops);
        write(DriveConfig.STOPS_QUEUE, QUEUE);
        refreshWidget();
    }

    static Stop current() {
        return current;
    }

    static boolean guiding() {
        return DriveConfig.on(DriveConfig.STOPS_ACTIVE);
    }

    /** Waze is guiding a drive now (its own state; the route is the fallback before the first report). */
    static boolean navigating() {
        return navKnown ? navigating : Drive.route != null;
    }

    // endregion

    // region trip

    /**
     * Starts the planned stops as one trip. During a drive the stops go in front of the current
     * destination; otherwise the last stop becomes the destination. Main thread.
     */
    static void startTrip(Context context, List<Stop> stops) {
        ensure();
        if (stops == null || stops.isEmpty()) return;
        List<Stop> list = new ArrayList<>(stops);
        savePlan(new ArrayList<Stop>());
        if (navigating()) {
            DriveConfig.set(DriveConfig.STOPS_ACTIVE, true);
            List<Stop> q = queue();
            q.addAll(list);
            saveQueue(q);
            Drive.log("stops: " + list.size() + " stop(s) added to the current drive");
            if (current == null) schedulePush(0);
            Hud.set("stops", T.f("Queued stops (%1$d)", q.size() + (current != null ? 1 : 0)), Hud.GREEN, 45, 6000);
            return;
        }
        Stop destination = list.remove(list.size() - 1);
        saveQueue(list);
        current = null;
        DriveConfig.set(DriveConfig.STOPS_ACTIVE, !list.isEmpty());
        Drive.MAIN.removeCallbacks(ENDED);
        ownTripStartAt = Drive.now();
        if (!DriveNav.navigate(context, destination.lat, destination.lon, destination.name)) {
            ownFallbackAt = Drive.now();
        }
        Drive.log("stops: trip to '" + destination.name + "' with " + list.size() + " stop(s) on the way");
    }

    /** Ends the guidance: the stops left are dropped (the drive they belonged to is over). */
    static void finish(String why) {
        if (guiding() || !queue().isEmpty()) Drive.log("stops: guidance over (" + why + ")");
        DriveConfig.set(DriveConfig.STOPS_ACTIVE, false);
        saveQueue(new ArrayList<Stop>());
        Drive.MAIN.removeCallbacks(PUSH);
        Hud.clear("stops");
    }

    /** Waze has no stop any more (a new drive replaced the old one). Main thread. */
    private static void dropCurrent() {
        current = null;
        nearCurrent = false;
        refreshWidget();
    }

    /**
     * Adds a stop to the current drive in the shortest order. With no Waze stop it becomes Waze's
     * stop; otherwise it joins the queue (or takes Waze's place when it clearly comes first, Waze's
     * stop then going back to the queue). Outside a drive it goes into the plan. Main thread.
     */
    static void addStop(Stop s, boolean quiet) {
        ensure();
        if (s == null) return;
        remember(s);
        if (!navigating()) {
            List<Stop> p = plan();
            p.add(s);
            savePlan(p);
            if (!quiet) Hud.set("stops", T.f("Stop added: %1$s (%2$d queued)", s.name, p.size()), Hud.GREEN, 45, 6000);
            return;
        }
        DriveConfig.set(DriveConfig.STOPS_ACTIVE, true);
        Location f = Drive.fix;
        Stop now = current;
        double la = f != null ? f.getLatitude() : s.lat;
        double lo = f != null ? f.getLongitude() : s.lon;
        double[] end = destination();
        List<Stop> q = queue();
        if (now == null) {
            // Waze has no stop yet: hand it straight over when the queue is empty, else order the queue
            if (q.isEmpty()) {
                pushNative(s);
            } else {
                int at = bestInsert(q, s, la, lo, end, false);
                q.add(at, s);
                saveQueue(q);
                schedulePush(0);
            }
        } else {
            List<Stop> seq = new ArrayList<>();
            seq.add(now);
            seq.addAll(q);
            int at = bestInsert(seq, s, la, lo, end, true);
            if (at == 0) {
                q.add(0, now);
                saveQueue(q);
                pushNative(s);
            } else {
                q.add(at - 1, s);
                saveQueue(q);
            }
        }
        int total = queue().size() + (current != null ? 1 : 0);
        if (!quiet) Hud.set("stops", T.f("Stop added: %1$s (%2$d queued)", s.name, total), Hud.GREEN, 45, 6000);
        Drive.log("stops: '" + s.name + "' added, order: " + order());
    }

    private static String order() {
        StringBuilder sb = new StringBuilder();
        Stop c = current;
        if (c != null) sb.append('[').append(c.name).append(']');
        for (Stop s : queue()) sb.append(sb.length() > 0 ? " > " : "").append(s.name);
        return sb.toString();
    }

    /** The end of Waze's route (the destination), or null. */
    private static double[] destination() {
        RouteTracker.Route r = Drive.route;
        if (r == null || r.size() < 2) return null;
        int n = r.size() - 1;
        return new double[] {r.lat[n], r.lon[n]};
    }

    private static void pushNative(Stop s) {
        current = s;
        nearCurrent = false;
        pushedAt = Drive.now();
        if (!DriveNav.addStop(s.lat, s.lon, s.name)) {
            Drive.log("stops: Waze refused '" + s.name + "', kept in the queue");
            current = null;
            List<Stop> q = queue();
            q.add(0, s);
            saveQueue(q);
            return;
        }
        refreshWidget();
    }

    private static void schedulePush(long delayMs) {
        Drive.MAIN.removeCallbacks(PUSH);
        Drive.MAIN.postDelayed(PUSH, delayMs);
    }

    /** Hands the first queued stop to Waze when Waze has none. */
    private static final Runnable PUSH = new Runnable() {
        @Override
        public void run() {
            if (!guiding() || current != null || !navigating()) return;
            List<Stop> q = queue();
            if (q.isEmpty()) return;
            Stop next = q.remove(0);
            saveQueue(q);
            pushNative(next);
            if (current == null) return;
            String line = T.f("Next stop: %1$s", next.name) + (q.isEmpty() ? "" : " (+" + q.size() + ")");
            Hud.set("stops", line, Hud.BLUE, 40, 8000);
            CarNotice.show(T.t("Stops"), line, 6000);
            Drive.log("stops: next stop '" + next.name + "' handed to Waze, " + q.size() + " left");
        }
    };

    /**
     * Where {@code s} goes in {@code seq} (index 0 = before the first) for the least extra straight
     * line from the car at (la, lo) to {@code end} (null: no fixed end). With {@code firstIsFixed},
     * index 0 is chosen only when it saves {@link #REPLACE_GAIN_M}; ties go to the later index. Pure.
     */
    static int bestInsert(List<Stop> seq, Stop s, double la, double lo, double[] end, boolean firstIsFixed) {
        int n = seq.size();
        int best = n;
        double bestCost = Double.MAX_VALUE;
        for (int i = n; i >= 0; i--) {
            Stop prev = i == 0 ? null : seq.get(i - 1);
            boolean prevValid = prev != null && !Double.isNaN(prev.lat) && !Double.isNaN(prev.lon);
            double pla = prevValid ? prev.lat : la;
            double plo = prevValid ? prev.lon : lo;
            double cost;
            if (i < n) {
                Stop nx = seq.get(i);
                if (Double.isNaN(nx.lat) || Double.isNaN(nx.lon)) continue;
                cost = dist(pla, plo, s.lat, s.lon) + dist(s.lat, s.lon, nx.lat, nx.lon) - dist(pla, plo, nx.lat, nx.lon);
            } else if (end != null) {
                cost = dist(pla, plo, s.lat, s.lon) + dist(s.lat, s.lon, end[0], end[1]) - dist(pla, plo, end[0], end[1]);
            } else {
                cost = dist(pla, plo, s.lat, s.lon);
            }
            if (i == 0 && firstIsFixed && n > 0) cost += REPLACE_GAIN_M;
            if (cost < bestCost - 1e-6) {
                bestCost = cost;
                best = i;
            }
        }
        return best;
    }

    // endregion

    // region native Waze hooks

    /**
     * Hook: {@code DriveToNativeManagerBase.p(lon, lat, title, ..., decided, waypoint, recents)}, the
     * single door of every Waze drive and stop. Returns true when the call is taken over: a second stop
     * while Waze already has one is queued instead of replacing Waze's stop. Never throws.
     */
    public static boolean onNativeNavigate(int lonE6, int latE6, String title, String venueId, String venueName,
                                           String id, String country, String state, String city, String street,
                                           String house, String context, boolean decided, boolean waypoint,
                                           boolean recents) {
        try {
            if (DriveNav.internal()) return false;
            double lat = latE6 / 1e6, lon = lonE6 / 1e6;
            if (lat == 0 && lon == 0) return false;
            String name = title == null || title.trim().isEmpty()
                    ? String.format(Locale.ROOT, "%.4f, %.4f", lat, lon) : title.trim();
            final Stop s = new Stop(name, lat, lon);
            if (!waypoint) {
                // the driver starts another drive: the stops of the old one are over
                Drive.MAIN.post(new Runnable() {
                    @Override
                    public void run() {
                        // our own deep-link fallback is not another drive
                        if (Drive.now() - ownFallbackAt <= FALLBACK_GRACE_MS) return;
                        dropCurrent(); // a new drive has no stop
                        if (guiding()) finish("new drive to " + s.name);
                    }
                });
                return false;
            }
            Drive.MAIN.post(new Runnable() {
                @Override
                public void run() {
                    remember(s);
                }
            });
            if (current == null) {
                // Waze's own single stop; known at once, so a second one added right after is queued
                current = s;
                nearCurrent = false;
                return false;
            }
            Drive.MAIN.post(new Runnable() {
                @Override
                public void run() {
                    addStop(s, false);
                }
            });
            return true;
        } catch (Throwable t) {
            Drive.log("stops: navigate hook failed " + t);
            return false;
        }
    }

    /** Hook: {@code onWaypointPositionChangedJNI(byte[])}, Waze's stop moved, was reached or removed. */
    public static void onWaypointPosition(byte[] bytes) {
        try {
            final double[] at = parsePosition(bytes);
            Drive.MAIN.post(new Runnable() {
                @Override
                public void run() {
                    onWaypoint(at);
                }
            });
        } catch (Throwable t) {
            Drive.log("stops: waypoint hook failed " + t);
        }
    }

    private static void onWaypoint(double[] at) {
        if (at == null) {
            Stop was = current;
            if (was != null && Drive.now() - pushedAt < SETTLE_MS) {
                // Waze clears its old stop while it takes the one just handed over: not a stop done
                Drive.log("stops: 'no stop' right after handing '" + was.name + "' over, ignored");
                return;
            }
            current = null;
            nearCurrent = false;
            if (was != null) Drive.log("stops: Waze's stop '" + was.name + "' done");
            if (guiding()) schedulePush(PUSH_DELAY_MS);
        } else {
            Stop c = current;
            if (c == null || Double.isNaN(c.lat) || dist(c.lat, c.lon, at[0], at[1]) > 300) {
                current = new Stop(nameNear(at[0], at[1]), at[0], at[1]);
                nearCurrent = false;
            }
        }
        refreshWidget();
    }

    /** Hook: {@code onNavigationStateChangedJNI(boolean navigating, int)}. */
    public static void onNavigationState(final boolean nav, int unused) {
        Drive.MAIN.post(new Runnable() {
            @Override
            public void run() {
                navigating = nav;
                navKnown = true;
                Drive.MAIN.removeCallbacks(ENDED);
                if (nav) {
                    if (guiding() && current == null) schedulePush(NAV_START_DELAY_MS);
                    return;
                }
                // a drive that comes back within seconds (Waze restarting it) is not over
                Drive.MAIN.postDelayed(ENDED, ENDED_DELAY_MS);
            }
        });
    }

    private static final long ENDED_DELAY_MS = 10_000;

    private static final Runnable ENDED = new Runnable() {
        @Override
        public void run() {
            if (navigating) return;
            current = null;
            nearCurrent = false;
            if (guiding() && Drive.now() - ownTripStartAt > TRIP_START_GRACE_MS) finish("drive ended");
            refreshWidget();
        }
    };

    /** Waze's route changed: a drive with stops waiting and no Waze stop gets the next one. */
    static void onRoute(RouteTracker.Route r) {
        if (r != null && guiding() && current == null && !queue().isEmpty()) schedulePush(NAV_START_DELAY_MS);
    }

    /** {latitude, longitude} of Waze's stop, or null when there is none. */
    private static double[] parsePosition(byte[] bytes) throws Exception {
        if (bytes == null || bytes.length == 0) return null;
        if (parseWaypoint == null) {
            Class<?> type = Class.forName(WAYPOINT_POSITION);
            parseWaypoint = type.getMethod("parseFrom", byte[].class);
            hasPosition = type.getMethod("hasPosition");
            getPosition = type.getMethod("getPosition");
        }
        Object msg = parseWaypoint.invoke(null, (Object) bytes);
        if (!Boolean.TRUE.equals(hasPosition.invoke(msg))) return null;
        Object pos = getPosition.invoke(msg);
        if (getLat == null) {
            getLat = pos.getClass().getMethod("getLatitude");
            getLon = pos.getClass().getMethod("getLongitude");
        }
        double la = ((Number) getLat.invoke(pos)).doubleValue() / 1e6;
        double lo = ((Number) getLon.invoke(pos)).doubleValue() / 1e6;
        if (la == 0 && lo == 0) return null;
        return new double[] {la, lo};
    }

    private static void remember(Stop s) {
        synchronized (RECENT) {
            RECENT.add(0, s);
            while (RECENT.size() > 12) RECENT.remove(RECENT.size() - 1);
        }
    }

    private static String nameNear(double la, double lo) {
        synchronized (RECENT) {
            for (Stop s : RECENT) if (dist(s.lat, s.lon, la, lo) < 300) return s.name;
        }
        for (Stop s : queue()) if (dist(s.lat, s.lon, la, lo) < 300) return s.name;
        return String.format(Locale.ROOT, "%.4f, %.4f", la, lo);
    }

    /**
     * Hook: entry of {@code com.waze.modules.navigation.y.a(com.waze.place.data.q)}.
     * Remembers the place the driver just selected in Waze's native search/Add-a-Stop flow.
     */
    public static void onWaypointCheck(Object genericPlace) {
        try {
            if (genericPlace == null) return;
            Object wazeAddr = Routes.call(genericPlace, "f");
            if (wazeAddr == null) return;
            Object coord = Routes.call(wazeAddr, "d");
            if (coord == null) return;
            Object laObj = Routes.call(coord, "a");
            Object loObj = Routes.call(coord, "b");
            if (!(laObj instanceof Number) || !(loObj instanceof Number)) return;
            double lat = ((Number) laObj).doubleValue();
            double lon = ((Number) loObj).doubleValue();
            if (lat == 0 && lon == 0) return;

            String name = "";
            Object item = Routes.call(genericPlace, "p");
            if (item != null) {
                Object t = Routes.call(item, "getTitle");
                if (t != null && !String.valueOf(t).trim().isEmpty()) name = String.valueOf(t).trim();
                else {
                    Object ad = Routes.call(item, "getAddress");
                    if (ad != null) name = String.valueOf(ad).trim();
                }
            }
            if (name.isEmpty()) {
                Object addr = Routes.call(wazeAddr, "b");
                if (addr != null) {
                    String s1 = str(Routes.call(addr, "b"));
                    String s2 = str(Routes.call(addr, "a"));
                    String s3 = str(Routes.call(addr, "f"));
                    StringBuilder sb = new StringBuilder();
                    if (!s1.isEmpty()) sb.append(s1);
                    if (!s2.isEmpty()) sb.append(sb.length() > 0 ? ", " : "").append(s2);
                    if (sb.length() == 0 && !s3.isEmpty()) sb.append(s3);
                    name = sb.toString();
                }
            }
            if (name.isEmpty()) name = String.format(Locale.ROOT, "%.4f, %.4f", lat, lon);
            pendingCandidate = new Stop(name, lat, lon);
            pendingAt = Drive.now();
        } catch (Throwable t) {
            Drive.log("stops: capture failed " + t);
        }
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    /**
     * Hook: entry of {@code com.waze.modules.navigation.w.a(g.d.e)} (showAlreadyHasWaypointPopup).
     * Returns true when we intercepted the popup and showed our multi-stop dialog instead.
     */
    public static boolean interceptExtraStop() {
        try {
            final Stop cand = pendingCandidate;
            if (cand == null || Drive.now() - pendingAt > 10_000L) return false;
            final Activity a = Drive.screen();
            if (a == null || a.isFinishing() || a.isDestroyed()) return false;
            pendingCandidate = null;
            Drive.MAIN.post(new Runnable() {
                @Override
                public void run() {
                    showExtraStopDialog(a, cand);
                }
            });
            return true;
        } catch (Throwable t) {
            Drive.log("stops: intercept failed " + t);
            return false;
        }
    }

    private static void showExtraStopDialog(final Activity a, final Stop cand) {
        if (a.isFinishing() || a.isDestroyed()) return;
        try {
            if (current == null) {
                // Waze has a stop we were not told about: keep it as the current one, by name only
                current = new Stop(T.t("Current stop"), Double.NaN, Double.NaN);
            }
            StringBuilder msg = new StringBuilder(cand.name);
            msg.append("\n\n").append(T.t("Waze guides to one stop at a time: the next one is added to the route as soon as the current stop is done."));
            AlertDialog dlg = new AlertDialog.Builder(a, DriveUi.dialogTheme(a))
                    .setTitle(T.t("Add another stop"))
                    .setMessage(msg.toString())
                    .setPositiveButton(T.t("Add stop"), new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface d, int which) {
                            addStop(cand, false);
                        }
                    })
                    .setNeutralButton(T.t("Manage stops"), new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface d, int which) {
                            addStop(cand, true);
                            openManager(a);
                        }
                    })
                    .setNegativeButton(T.t("New drive"), new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface d, int which) {
                            finish("new drive to " + cand.name);
                            dropCurrent();
                            DriveNav.navigate(a, cand.lat, cand.lon, cand.name);
                        }
                    })
                    .show();
            DriveUi.styleDialog(a, dlg);
        } catch (Throwable t) {
            Drive.log("stops: dialog failed " + t);
        }
    }

    /**
     * Hook: end of {@code AddAStopWidget.j()}. Shows the queued stops, in order, inside Waze's bottom
     * ETA drawer while a trip with several stops is guided.
     */
    public static void decorateAddStopWidget(LinearLayout w) {
        try {
            if (w == null) return;
            widget = new WeakReference<>(w);
            View existing = w.findViewWithTag(WIDGET_TAG);
            if (existing != null) w.removeView(existing);
            List<Stop> q = queue();
            if (!guiding() || q.isEmpty()) return;

            final Context c = w.getContext();
            LinearLayout bar = new LinearLayout(c);
            bar.setTag(WIDGET_TAG);
            bar.setOrientation(LinearLayout.HORIZONTAL);
            bar.setGravity(Gravity.CENTER_VERTICAL);
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(DriveUi.dp(c, 20));
            bg.setColor(DriveUi.cardSurface(c));
            bg.setStroke(DriveUi.dp(c, 1), DriveUi.isNight(c) ? 0x33FFFFFF : 0x1F000000);
            bar.setBackground(bg);
            int ph = DriveUi.dp(c, 14), pv = DriveUi.dp(c, 10);
            bar.setPadding(ph, pv, ph, pv);

            LinearLayout texts = new LinearLayout(c);
            texts.setOrientation(LinearLayout.VERTICAL);
            TextView label = new TextView(c);
            label.setText(T.f("Queued stops (%1$d)", q.size()));
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            label.setTypeface(Typeface.DEFAULT_BOLD);
            label.setTextColor(DriveUi.textPrimary(c));
            texts.addView(label);
            StringBuilder names = new StringBuilder();
            for (Stop s : q) names.append(names.length() > 0 ? " → " : "").append(s.name);
            TextView line = new TextView(c);
            line.setText(names.toString());
            line.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            line.setTextColor(DriveUi.textMuted(c));
            line.setSingleLine(true);
            line.setEllipsize(TextUtils.TruncateAt.END);
            texts.addView(line);
            bar.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView action = DriveUi.chip(c, T.t("Manage stops"), DriveUi.accent(c), Color.WHITE);
            bar.addView(action);
            bar.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    openManager(c);
                }
            });

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            int m = DriveUi.dp(c, 12);
            lp.setMargins(m, DriveUi.dp(c, 8), m, DriveUi.dp(c, 4));
            w.addView(bar, lp);
        } catch (Throwable t) {
            Drive.log("stops widget: " + t);
        }
    }

    private static void refreshWidget() {
        refreshMap();
        final LinearLayout w = widget == null ? null : widget.get();
        if (w == null) return;
        Drive.MAIN.post(new Runnable() {
            @Override
            public void run() {
                decorateAddStopWidget(w);
            }
        });
    }

    private static final int MAP_COLOR = 0xFF7B1FA2;

    /**
     * The stops on Waze's maps (phone and car), numbered in visiting order: Waze's stop, then the
     * queue during a drive; the planned stops otherwise.
     */
    static void refreshMap() {
        Drive.MAIN.post(new Runnable() {
            @Override
            public void run() {
                List<Stop> seq = new ArrayList<>();
                if (guiding()) {
                    Stop c = current;
                    if (c != null) seq.add(c);
                    seq.addAll(queue());
                } else {
                    seq.addAll(plan());
                }
                RadarApi.mapLabels("stops", mapLabels(seq));
            }
        });
    }

    /** Map labels {latE6, lonE6, color, "n · name"} for stops in order; unknown places are skipped. Pure. */
    static List<Object[]> mapLabels(List<Stop> seq) {
        List<Object[]> out = new ArrayList<>();
        for (int i = 0; i < seq.size(); i++) {
            Stop s = seq.get(i);
            if (Double.isNaN(s.lat) || Double.isNaN(s.lon)) continue;
            String name = s.name == null ? "" : s.name.trim();
            if (name.length() > 28) name = name.substring(0, 27) + "…";
            out.add(new Object[] {(int) Math.round(s.lat * 1e6), (int) Math.round(s.lon * 1e6), MAP_COLOR,
                    (i + 1) + (name.isEmpty() ? "" : " · " + name)});
        }
        return out;
    }

    static void openManager(Context c) {
        try {
            Intent i = new Intent(c, StopsActivity.class);
            if (!(c instanceof Activity)) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
        } catch (Throwable t) {
            Drive.log("stops: open manager failed " + t);
        }
    }

    // endregion

    /** Backup for a silent Waze: stopped next to its stop, then drove away, the stop is done. */
    static void onFix(Location f, float sp) {
        Stop c = current;
        if (c == null || !guiding() || Double.isNaN(c.lat)) return;
        float[] d = new float[1];
        Location.distanceBetween(f.getLatitude(), f.getLongitude(), c.lat, c.lon, d);
        if (d[0] <= NEAR_M) {
            nearCurrent = true;
        } else if (nearCurrent && d[0] > LEFT_M && sp > 15 / 3.6f) {
            Drive.log("stops: left '" + c.name + "' without a word from Waze, next one");
            current = null;
            nearCurrent = false;
            refreshWidget();
            schedulePush(1000);
        }
    }

    /**
     * The shortest order through the stops from a start point (straight-line distances): nearest
     * neighbour, then 2-opt until no swap shortens the drive. With {@code keepLast}, the last stop stays
     * the final destination. Pure, for tests.
     */
    static List<Stop> optimise(List<Stop> stops, double fromLat, double fromLon, boolean keepLast) {
        int n = stops.size();
        if (n < 3 && !(n == 2 && !keepLast)) return new ArrayList<>(stops);
        List<Stop> pool = new ArrayList<>(stops);
        Stop end = keepLast ? pool.remove(n - 1) : null;
        List<Stop> route = new ArrayList<>();
        double la = fromLat, lo = fromLon;
        while (!pool.isEmpty()) {
            int best = 0;
            double bd = Double.MAX_VALUE;
            for (int i = 0; i < pool.size(); i++) {
                double d = dist(la, lo, pool.get(i).lat, pool.get(i).lon);
                if (d < bd) {
                    bd = d;
                    best = i;
                }
            }
            Stop s = pool.remove(best);
            route.add(s);
            la = s.lat;
            lo = s.lon;
        }
        boolean improved = true;
        int guard = 0;
        while (improved && guard++ < 200) {
            improved = false;
            for (int i = 0; i < route.size() - 1; i++) {
                for (int j = i + 1; j < route.size(); j++) {
                    double before = length(route, fromLat, fromLon, end);
                    reverse(route, i, j);
                    if (length(route, fromLat, fromLon, end) + 1 < before) {
                        improved = true;
                    } else {
                        reverse(route, i, j);
                    }
                }
            }
        }
        if (end != null) route.add(end);
        return route;
    }

    static double length(List<Stop> route, double fromLat, double fromLon, Stop end) {
        double total = 0, la = fromLat, lo = fromLon;
        for (Stop s : route) {
            total += dist(la, lo, s.lat, s.lon);
            la = s.lat;
            lo = s.lon;
        }
        if (end != null) total += dist(la, lo, end.lat, end.lon);
        return total;
    }

    private static void reverse(List<Stop> l, int i, int j) {
        while (i < j) {
            Stop t = l.get(i);
            l.set(i, l.get(j));
            l.set(j, t);
            i++;
            j--;
        }
    }

    static double dist(double la1, double lo1, double la2, double lo2) {
        double x = Math.toRadians(lo2 - lo1) * Math.cos(Math.toRadians((la1 + la2) / 2));
        double y = Math.toRadians(la2 - la1);
        return Math.sqrt(x * x + y * y) * 6_371_000;
    }
}
