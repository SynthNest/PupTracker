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
    private final double cos;
    final int corridor;

    RouteGuide(int[][] pts, int corridor) {
        this.pts = pts;
        this.corridor = corridor;
        cos = Math.cos(pts[0][0] / E5 * Math.PI / 180);
        xy = new double[pts.length][];
        for (int i = 0; i < pts.length; i++) xy[i] = project(pts[i][0] / E5, pts[i][1] / E5);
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
