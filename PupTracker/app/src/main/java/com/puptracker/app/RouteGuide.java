package com.puptracker.app;

/**
 * Walking routes (2.19.0): the little bit of route maths the walk service needs while the app may be closed, to buzz
 * when the walker has left the route and when they're back. The real result (how much was walked, every detour) is
 * worked out by the app's rules (core.js analyzeWalk) from the recorded fixes; these numbers match its thresholds.
 */
final class RouteGuide {
    static final long OFF_MS = 30_000;     // off the route only counts after this long in a row…
    static final int OFF_EXTRA = 20;       // …and this far beyond the corridor (m) at its furthest
    private static final double E5 = 100_000, EARTH = 6_371_000;

    private final int[][] pts;             // [latE5, lngE5]
    private final double[][] xy;           // the same in metres around the first point: [east, north]
    private final double[] cum;            // metres along the route to each point (2.22.0)
    private final double cos;
    final int corridor;

    RouteGuide(int[][] pts, int corridor) {
        this.pts = pts;
        this.corridor = corridor;
        cos = Math.cos(pts[0][0] / E5 * Math.PI / 180);
        xy = new double[pts.length][];
        for (int i = 0; i < pts.length; i++) xy[i] = project(pts[i][0] / E5, pts[i][1] / E5);
        cum = new double[pts.length];
        for (int i = 1; i < pts.length; i++) cum[i] = cum[i - 1] + Math.hypot(xy[i][0] - xy[i - 1][0], xy[i][1] - xy[i - 1][1]);
    }

    private double[] project(double lat, double lng) {
        double k = Math.PI / 180 * EARTH;
        return new double[]{(lng - pts[0][1] / E5) * k * cos, (lat - pts[0][0] / E5) * k};
    }

    /** {metres to the route, bearing in degrees (0 = north) from here to its nearest point}. */
    double[] toRoute(double lat, double lng) {
        double[] p = project(lat, lng);
        double best = Double.MAX_VALUE, bx = 0, by = 0;
        for (int i = 1; i < xy.length; i++) {
            double[] a = xy[i - 1], b = xy[i];
            double dx = b[0] - a[0], dy = b[1] - a[1], len2 = dx * dx + dy * dy;
            double t = len2 == 0 ? 0 : Math.max(0, Math.min(1, ((p[0] - a[0]) * dx + (p[1] - a[1]) * dy) / len2));
            double qx = a[0] + t * dx, qy = a[1] + t * dy, d = Math.hypot(qx - p[0], qy - p[1]);
            if (d < best) { best = d; bx = qx; by = qy; }
        }
        double bearing = (Math.toDegrees(Math.atan2(bx - p[0], by - p[1])) + 360) % 360;
        return new double[]{best, bearing};
    }

    double total() { return cum[cum.length - 1]; }

    /**
     * How far along the route a position is (metres): of the stretches about as near as the nearest one, the one that
     * carries on forward from prev (NaN at the start), so out and back or a loop follows the route. As core.js analyzeWalk.
     */
    double along(double lat, double lng, double prev) {
        double[] p = project(lat, lng), d = new double[xy.length], s = new double[xy.length];
        double best = Double.MAX_VALUE;
        for (int i = 1; i < xy.length; i++) {
            double[] a = xy[i - 1], b = xy[i];
            double dx = b[0] - a[0], dy = b[1] - a[1], len2 = dx * dx + dy * dy;
            double t = len2 == 0 ? 0 : Math.max(0, Math.min(1, ((p[0] - a[0]) * dx + (p[1] - a[1]) * dy) / len2));
            d[i] = Math.hypot(a[0] + t * dx - p[0], a[1] + t * dy - p[1]);
            s[i] = cum[i - 1] + t * (cum[i] - cum[i - 1]);
            best = Math.min(best, d[i]);
        }
        double ahead = Double.MAX_VALUE, first = Double.MAX_VALUE, near = Double.NaN;
        for (int i = 1; i < xy.length; i++) {
            if (d[i] > best + 10) continue;
            first = Math.min(first, s[i]);
            if (s[i] >= prev - 3) ahead = Math.min(ahead, s[i]);
            if (Double.isNaN(near) || Math.abs(s[i] - prev) < Math.abs(near - prev)) near = s[i];
        }
        if (Double.isNaN(prev)) return first;
        return ahead != Double.MAX_VALUE ? ahead : near;
    }

    /**
     * The bends to say out loud (2.22.0). The app works them out (core.js routeTurns: metres along the route, degrees,
     * + = right); this says when the walker gets to one: once on the way to it, and again at it if that was a while ago.
     */
    static final class Turns {
        static final int SOON = 1, NOW = 2, FINISH = 3;
        private static final int AHEAD = 45, AT = 14;
        private final RouteGuide g;
        private final double[][] turns;
        private final double[] saidAt;       // how far off each bend was when it was announced, 0 = not yet
        private final boolean[] saidNow;
        private boolean saidFinish;
        private double s = Double.NaN, walked;
        double distance, degrees;

        Turns(RouteGuide g, double[][] turns) { this.g = g; this.turns = turns; saidAt = new double[turns.length]; saidNow = new boolean[turns.length]; }

        /** 0, or what to say: SOON / NOW (distance, degrees) or FINISH. */
        int update(double lat, double lng, float accuracy) {
            if (accuracy > 50) return 0;
            double slack = Math.min(accuracy > 0 ? accuracy : 20, 30);
            if (g.toRoute(lat, lng)[0] > g.corridor + slack) return 0; // off the route: the other message says so
            double now = g.along(lat, lng, s);
            if (!Double.isNaN(s) && now > s && now - s <= 80) walked += now - s;
            s = now;
            for (int i = 0; i < turns.length; i++) {
                double left = turns[i][0] - s;
                if (left < -6) continue;
                if (left > AHEAD) break;
                distance = Math.max(0, left); degrees = turns[i][1];
                if (left <= AT) {
                    if (saidNow[i]) continue;
                    saidNow[i] = true;
                    if (saidAt[i] > 0 && saidAt[i] < AT + 14) continue; // only just said
                    return NOW;
                }
                if (saidAt[i] == 0) { saidAt[i] = left; return SOON; }
                break;
            }
            if (!saidFinish && g.total() - s <= 30 && walked >= g.total() * 0.6) { saidFinish = true; return FINISH; }
            return 0;
        }
    }

    /** A distance to say or show: round numbers, in metres or in feet and miles. */
    static String distance(double m, boolean feet, boolean spoken) {
        if (feet) {
            double f = m * 3.28084;
            if (f < 1000) return (int) Math.max(10, f < 200 ? Math.round(f / 10) * 10 : Math.round(f / 50) * 50) + (spoken ? " feet" : " ft");
            return String.format(java.util.Locale.ROOT, "%.1f", m / 1609.344) + (spoken ? " miles" : " mi");
        }
        if (m < 995) return (int) Math.max(5, m < 100 ? Math.round(m / 5) * 5 : Math.round(m / 10) * 10) + (spoken ? " metres" : " m");
        return String.format(java.util.Locale.ROOT, "%.1f", m / 1000) + (spoken ? " kilometres" : " km");
    }

    static String compass(double deg) {
        String[] w = {"north", "north-east", "east", "south-east", "south", "south-west", "west", "north-west"};
        return w[(int) Math.round(((deg % 360) + 360) % 360 / 45) % 8];
    }

    /** Follows the walk fix by fix and says when the walker went off the route (for real) and when they came back. */
    static final class Watch {
        static final int NOTHING = 0, WENT_OFF = 1, CAME_BACK = 2;
        private final RouteGuide g;
        private long offSince;
        private double offMax;
        private boolean told;
        double lastDistance, lastBearing;
        boolean offNow;

        Watch(RouteGuide g) { this.g = g; }

        /** Off the route for real right now (the buzz has gone). */
        boolean toldOff() { return told; }

        int update(double lat, double lng, float accuracy, long at) {
            if (accuracy > 50) return NOTHING; // too vague to judge
            double[] r = g.toRoute(lat, lng);
            lastDistance = r[0]; lastBearing = r[1];
            double slack = Math.min(accuracy > 0 ? accuracy : 20, 30);
            boolean off = r[0] > g.corridor + slack;
            offNow = off;
            if (off) {
                if (offSince == 0) offSince = at;
                offMax = Math.max(offMax, r[0]);
                if (!told && at - offSince >= OFF_MS && offMax >= g.corridor + OFF_EXTRA) { told = true; return WENT_OFF; }
                return NOTHING;
            }
            boolean was = told;
            offSince = 0; offMax = 0; told = false;
            return was ? CAME_BACK : NOTHING;
        }
    }
}
