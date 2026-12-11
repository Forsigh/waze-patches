package io.github.forsigh.waze.extension.audioapps.radars;

import io.github.forsigh.waze.extension.audioapps.DebugLog;

import java.lang.reflect.Method;
import java.util.List;

/**
 * The route Waze is guiding along, as the polyline its native side reports
 * ({@code ActiveNavigationRouteNativeManagerBase.onRouteGeometryUpdatedJNI}, a protobuf of integer
 * positions). With a route the question "is this camera ahead on my road" has an exact answer: the
 * camera sits on the polyline, and the distance to it is the distance along the polyline, bends
 * included. Radarbot gets the same answer from a routing server; here Waze already has the road.
 * <p>
 * The message is read through Waze's own generated classes by reflection, so a renamed obfuscated
 * base class cannot break it: only the public protobuf message names are used, and a failure leaves
 * the radars on their free-driving mode.
 */
final class RouteTracker {
    private static final String TAG = "ForsighRadars";
    private static final String GEOMETRY = "com.waze.jni.protos.navigate.PolylineGeometry";

    /** One immutable polyline: points, and the distance along it at each point. */
    static final class Route {
        final double[] lat;
        final double[] lon;
        final double[] cum;
        final double cosLat;

        Route(double[] lat, double[] lon) {
            this.lat = lat;
            this.lon = lon;
            this.cum = new double[lat.length];
            double mid = lat.length == 0 ? 0 : lat[lat.length / 2];
            this.cosLat = Math.cos(Math.toRadians(mid));
            for (int i = 1; i < lat.length; i++) {
                cum[i] = cum[i - 1] + meters(lat[i - 1], lon[i - 1], lat[i], lon[i]);
            }
        }

        int size() {
            return lat.length;
        }

        double length() {
            return cum.length == 0 ? 0 : cum[cum.length - 1];
        }
    }

    /** Where a point falls on the route. */
    static final class Fit {
        /** Metres along the route. */
        final double along;
        /** Metres between the point and the route. */
        final double lateral;
        /** Index of the segment the point projects on. */
        final int segment;
        /** Direction of travel on that segment (degrees). */
        final double bearing;

        Fit(double along, double lateral, int segment, double bearing) {
            this.along = along;
            this.lateral = lateral;
            this.segment = segment;
            this.bearing = bearing;
        }
    }

    private static volatile Route route;
    /** Segment the car was last on: the next search starts there. */
    private static int progress;

    private RouteTracker() {
    }

    static Route current() {
        return route;
    }

    static boolean active() {
        Route r = route;
        return r != null && r.size() >= 2;
    }

    /** A new route (or the same one, reshaped): replaces the old one. */
    static void onGeometry(byte[] bytes, boolean dump) {
        try {
            Class<?> type = Class.forName(GEOMETRY);
            Method parse = type.getMethod("parseFrom", byte[].class);
            Object message = parse.invoke(null, (Object) bytes);
            List<?> positions = (List<?>) type.getMethod("getPositionList").invoke(message);
            int n = positions.size();
            if (n < 2) {
                DebugLog.log(TAG, "route: geometry with " + n + " point(s), ignored");
                return;
            }
            Method getLat = positions.get(0).getClass().getMethod("getLatitude");
            Method getLon = positions.get(0).getClass().getMethod("getLongitude");
            double[] lat = new double[n];
            double[] lon = new double[n];
            for (int i = 0; i < n; i++) {
                Object p = positions.get(i);
                lat[i] = ((Number) getLat.invoke(p)).doubleValue() / 1e6;
                lon[i] = ((Number) getLon.invoke(p)).doubleValue() / 1e6;
            }
            if (Math.abs(lat[0]) > 90 || Math.abs(lon[0]) > 180) {
                DebugLog.log(TAG, "route: coordinates out of range, ignored (unit changed?)");
                return;
            }
            Route r = new Route(lat, lon);
            synchronized (RouteTracker.class) {
                route = r;
                progress = 0;
            }
            DebugLog.log(TAG, "route: " + n + " points, " + Math.round(r.length()) + " m");
            if (dump) {
                // test builds only: lets the drive simulator follow the exact road Waze guides along
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < n; i++) {
                    sb.append(String.format(java.util.Locale.ROOT, "%.6f,%.6f;", lat[i], lon[i]));
                    if (sb.length() > 3000 || i == n - 1) {
                        android.util.Log.i("ForsighRouteDump", sb.toString());
                        sb.setLength(0);
                    }
                }
            }
        } catch (Throwable t) {
            DebugLog.log(TAG, "route: geometry unreadable: " + t);
        }
    }

    /** Navigation over (arrived, cancelled): back to free driving. */
    static void clear() {
        if (route != null) DebugLog.log(TAG, "route: cleared");
        synchronized (RouteTracker.class) {
            route = null;
            progress = 0;
        }
    }

    /**
     * Where the car is on the route, searching from where it was last: forward first (a car moves
     * ahead), then the whole route (a reroute, a jump). Null when the car is farther than
     * {@code maxLateral} metres from every segment.
     */
    static Fit locate(Route r, double lat, double lon, double maxLateral) {
        int n = r.size();
        int from = Math.max(0, progress - 8);
        int to = Math.min(n - 1, progress + 400);
        Fit best = scan(r, lat, lon, from, to);
        if (best == null || best.lateral > maxLateral) {
            best = scan(r, lat, lon, 0, n - 1);
        }
        if (best == null || best.lateral > maxLateral) return null;
        progress = best.segment;
        return best;
    }

    /**
     * A camera's place on the route, searching only the stretch ahead of the car's segment: a
     * camera on the road behind, or on the opposite carriageway, is not ahead.
     */
    static Fit ahead(Route r, int fromSegment, double lat, double lon, double reachMeters) {
        int n = r.size();
        int start = Math.max(0, fromSegment - 1);
        double limit = r.cum[Math.min(n - 1, Math.max(0, fromSegment))] + reachMeters + 200;
        int end = start;
        while (end < n - 1 && r.cum[end] < limit) end++;
        return scan(r, lat, lon, start, end);
    }

    /** Closest segment of [from, to] to the point. */
    private static Fit scan(Route r, double lat, double lon, int from, int to) {
        if (from >= to) from = Math.max(0, to - 1);
        double bestD2 = Double.MAX_VALUE;
        int bestI = -1;
        double bestT = 0;
        double k = r.cosLat * 111320.0;
        double m = 110574.0;
        for (int i = from; i < to && i + 1 < r.size(); i++) {
            double ax = (r.lon[i] - lon) * k, ay = (r.lat[i] - lat) * m;
            double bx = (r.lon[i + 1] - lon) * k, by = (r.lat[i + 1] - lat) * m;
            double dx = bx - ax, dy = by - ay;
            double len2 = dx * dx + dy * dy;
            double t = len2 == 0 ? 0 : Math.max(0, Math.min(1, -(ax * dx + ay * dy) / len2));
            double px = ax + t * dx, py = ay + t * dy;
            double d2 = px * px + py * py;
            if (d2 < bestD2) {
                bestD2 = d2;
                bestI = i;
                bestT = t;
            }
        }
        if (bestI < 0) return null;
        double segLen = r.cum[bestI + 1] - r.cum[bestI];
        double bearing = Math.toDegrees(Math.atan2((r.lon[bestI + 1] - r.lon[bestI]) * k,
                (r.lat[bestI + 1] - r.lat[bestI]) * m));
        bearing = (bearing + 360) % 360;
        return new Fit(r.cum[bestI] + bestT * segLen, Math.sqrt(bestD2), bestI, bearing);
    }

    private static double meters(double la1, double lo1, double la2, double lo2) {
        float[] out = new float[1];
        android.location.Location.distanceBetween(la1, lo1, la2, lo2, out);
        return out[0];
    }
}
