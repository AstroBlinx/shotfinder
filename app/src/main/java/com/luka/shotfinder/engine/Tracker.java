package com.luka.shotfinder.engine;

/**
 * Works out how far the scene moved between two frames (pure Java).
 * Used to keep a locked frame glued to the scene while you move the phone.
 */
public final class Tracker {
    private final int gw, gh;
    private float[] prev;
    private final int R = 6;              // search radius in grid cells
    public float dx, dy;                  // motion of the scene, grid cells
    public boolean ok;

    public Tracker(int gw, int gh) { this.gw = gw; this.gh = gh; }

    public void reset() { prev = null; }

    /** @param cur blurred luma, gw*gh. Returns true when a reliable shift was found. */
    public boolean update(float[] cur) {
        ok = false; dx = 0; dy = 0;
        if (prev == null) { prev = cur.clone(); return false; }
        int size = 2 * R + 1;
        float[] cost = new float[size * size];
        float best = Float.MAX_VALUE; int bu = 0, bv = 0;
        double meanCost = 0;
        for (int v = -R; v <= R; v++) for (int u = -R; u <= R; u++) {
            double sum = 0; int cnt = 0;
            for (int y = R; y < gh - R; y += 1) {
                int row = y * gw, prow = (y - v) * gw;
                for (int x = R; x < gw - R; x += 1) {
                    sum += Math.abs(cur[row + x] - prev[prow + x - u]);
                    cnt++;
                }
            }
            float c = (float) (sum / Math.max(1, cnt));
            cost[(v + R) * size + (u + R)] = c;
            meanCost += c;
            if (c < best) { best = c; bu = u; bv = v; }
        }
        meanCost /= cost.length;
        float fx = bu, fy = bv;
        if (bu > -R && bu < R) fx += parabola(cost[(bv + R) * size + bu + R - 1], best, cost[(bv + R) * size + bu + R + 1]);
        if (bv > -R && bv < R) fy += parabola(cost[(bv + R - 1) * size + bu + R], best, cost[(bv + R + 1) * size + bu + R]);
        System.arraycopy(cur, 0, prev, 0, cur.length);
        // a flat or totally changed image gives no clear minimum: don't trust it
        ok = meanCost > 1.5 && best < meanCost * 0.75 && Math.abs(bu) < R && Math.abs(bv) < R;
        if (ok) { dx = fx; dy = fy; }
        return ok;
    }

    private static float parabola(float a, float b, float c) {
        float d = a - 2 * b + c;
        if (d <= 1e-6f) return 0;
        float o = 0.5f * (a - c) / d;
        return Math.max(-0.5f, Math.min(0.5f, o));
    }
}
