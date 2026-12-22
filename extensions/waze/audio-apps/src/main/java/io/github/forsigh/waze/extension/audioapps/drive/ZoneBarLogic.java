package io.github.forsigh.waze.extension.audioapps.drive;

/**
 * Pure math for the Average speed zone bar. No Android types, so it runs in plain JVM checks.
 *
 * <p>Colour banding: at or under the limit is green; over the limit but inside the driver's
 * tolerance band is amber; beyond the tolerance is red.
 */
public final class ZoneBarLogic {
    public static final int GREEN_BAND = 0;
    public static final int AMBER_BAND = 1;
    public static final int RED_BAND = 2;

    private ZoneBarLogic() {
    }

    public static float clamp01(float v) {
        if (Float.isNaN(v) || v < 0f) return 0f;
        return Math.min(1f, v);
    }

    /** Progress from a native percent (0..100), or -1 when percent is not usable. */
    public static float fromPercent(int percent) {
        if (percent < 0 || percent > 100) return -1f;
        return clamp01(percent / 100f);
    }

    /** Progress from remaining metres against the remaining distance seen on zone entry. */
    public static float fromRemaining(int entryLeftM, int leftM) {
        if (entryLeftM <= 50 || leftM < 0) return -1f;
        float p = (entryLeftM - (float) leftM) / entryLeftM;
        return clamp01(p);
    }

    /** Extra km/h a driver is allowed above the limit before red (max of percent and floor). */
    public static float allowanceKmh(int limitKmh, int tolPct, int tolMin) {
        if (limitKmh <= 0) return 0f;
        int p = Math.max(0, tolPct);
        int m = Math.max(0, tolMin);
        return Math.max(m, limitKmh * (p / 100f));
    }

    /** 0 = green (at/under limit), 1 = amber (inside tolerance), 2 = red (above tolerance). */
    public static int band(int avgKmh, int limitKmh, int tolPct, int tolMin) {
        if (avgKmh < 0 || limitKmh <= 0) return GREEN_BAND;
        if (avgKmh <= limitKmh) return GREEN_BAND;
        return avgKmh > limitKmh + allowanceKmh(limitKmh, tolPct, tolMin) ? RED_BAND : AMBER_BAND;
    }

    /** Converts a value delivered in Waze's speedometer unit into km/h. */
    public static int shownLimitToKmh(int shown, boolean metric) {
        if (shown <= 0) return -1;
        return metric ? shown : Math.round(shown * 1.609344f);
    }

    /** Converts the speedometer callback's average-zone speed parameter into km/h (-1 unknown). */
    public static int avgParamToKmh(int avgParam, boolean metric) {
        if (avgParam < 0) return -1;
        return metric ? avgParam : Math.round(avgParam * 1.609344f);
    }
}
