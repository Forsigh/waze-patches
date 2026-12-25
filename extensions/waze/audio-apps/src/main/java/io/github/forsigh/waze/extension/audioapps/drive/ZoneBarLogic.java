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

    /** Progress from remaining metres against the remaining distance seen on zone entry. */
    public static float fromRemaining(int entryLeftM, int leftM) {
        if (entryLeftM <= 50 || leftM < 0) return -1f;
        float p = (entryLeftM - (float) leftM) / entryLeftM;
        return clamp01(p);
    }

    /** Average km/h over [doneM] metres in [ms], or -1 while too short to mean anything. */
    public static int averageKmh(int doneM, long ms) {
        if (doneM < 100 || ms < 5_000L) return -1;
        int kmh = Math.round(doneM * 3600f / ms);
        return kmh > 300 ? -1 : kmh;
    }

    /**
     * False when the distance left did not just go down with the drive in [ms]: a route started, stopped or
     * recalculated inside the zone has Waze measure it to another end.
     */
    public static boolean continuous(int lastLeftM, int leftM, long ms) {
        return leftM <= lastLeftM + 150 && lastLeftM - leftM <= 100 + ms / 10;
    }

    /** True when a zone Waze reports as new is the one it dropped [ms] ago, well before its end. */
    public static boolean sameZone(int lastLeftM, long ms) {
        return lastLeftM > 300 && ms < 10_000L;
    }

    /**
     * Our own average: the distance done in the zone over the time since it was entered. Waze's updates may
     * stop for a while (another app in front, no GPS), and it often repeats the last distance just before
     * the new one: a step is judged by the time since the car last moved on, not since the last update.
     */
    public static final class Average {
        private static final long SILENCE_MS = 3_000L; // Waze sends an update about every second
        private static final long LOST_MS = 90_000L; // silent for that long, the zone may be another one

        private int entryLeftM = -1; // distance left when the zone was entered
        private long entryAt;
        private int leftM = -1;
        private long updatedAt; // last update
        private long countedAt; // when [leftM] was reached: the time the average counts to
        private int movedLeftM; // the car last moved on for real here: a few metres may be only noise
        private long movedAt;
        private boolean standing;

        /** Waze's speedometer: 0 on a stopped car, negative without GPS. */
        public void speed(int speed, long now) {
            if (standing && speed != 0) countedAt = Math.max(countedAt, now); // the stop counts to its end
            standing = speed == 0;
        }

        /** Takes a distance left. True when the average did not just go on: a new zone, or another end. */
        public boolean update(int left, boolean entered, long now) {
            if (left < 0) return false;
            long silence = now - updatedAt;
            if (silence >= SILENCE_MS) movedLeftM = leftM;
            else if (standing) movedAt = now;
            boolean lost = silence >= LOST_MS && Math.abs(leftM - left) > 100; // else it was a long stop
            boolean fresh = leftM < 0 || lost || entered && !sameZone(leftM, silence);
            boolean other = !fresh && !continuous(leftM, left, now - movedAt);
            if (fresh) {
                entryLeftM = left;
                entryAt = now;
            } else if (other) {
                // Waze measures to another end. How far the car went since is unknown: that time is left out too.
                entryLeftM += left - leftM;
                if (!standing) entryAt += now - countedAt;
            }
            if (fresh || other || movedLeftM - left >= 20) {
                movedLeftM = left;
                movedAt = now;
            }
            if (fresh || standing || left != leftM) countedAt = now;
            if (left != leftM || silence < LOST_MS) updatedAt = now; // the old distance again ends no long silence
            leftM = left;
            return fresh || other;
        }

        /**
         * The average, -1 while unknown. Without a new distance the time only runs on a stopped car: on a
         * moving one the distance is late, and the average would drop and jump back.
         */
        public int kmh(long now) {
            return averageKmh(entryLeftM - leftM, (standing ? now : countedAt) - entryAt);
        }

        public int entryLeftM() {
            return entryLeftM;
        }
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

    /**
     * Width of the car card: [wantedW], less where the car screen has not that much room between AA's side
     * cards and Waze's speedometer, never under [minW]. [areaW] is the map's stable area, 0 unknown.
     */
    public static int carBarWidth(int wantedW, int minW, int areaW, int speedoW, int gap) {
        if (areaW <= 0) return wantedW;
        int room = areaW - speedoW - 2 * gap;
        return Math.max(Math.min(minW, wantedW), Math.min(wantedW, room));
    }

    /**
     * Clear pixels to add on the right of the card. Waze centres its bottom pill in the stable area, without
     * minding the speedometer in the right corner: with these the drawn card ends before it.
     */
    public static int carBarPad(int barW, int areaW, int speedoW, int gap) {
        if (areaW <= 0 || speedoW <= 0) return 0;
        int over = areaW / 2 + barW / 2 - (areaW - speedoW - gap);
        int room = areaW / 2 - barW / 2 - gap; // moving further would put the bar under the side card
        return 2 * Math.max(0, Math.min(over, room));
    }

    /** Converts the speedometer callback's average-zone speed parameter into km/h (-1 unknown). */
    public static int avgParamToKmh(int avgParam, boolean metric) {
        if (avgParam < 0) return -1;
        return metric ? avgParam : Math.round(avgParam * 1.609344f);
    }
}
