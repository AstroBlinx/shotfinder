package com.luka.shotfinder.engine;

import java.util.List;

/**
 * The "brain": reads a small colour grid of the viewfinder and finds the best frame.
 * Pure Java, no Android classes, so it can be unit-tested anywhere.
 *
 * Grid cells are square, so a frame's aspect ratio in grid units equals its real aspect.
 * Boxes handed in and out of the public API are normalised to the viewfinder (0..1).
 */
public final class Composer {

    // ---- scene types: each one changes the framing rules, the coaching tip and the auto edit ----
    public static final String AUTO = "Auto", PORTRAIT = "Portrait", PET = "Pet", FOOD = "Food",
            LANDSCAPE = "Landscape", SUNSET = "Sunset", NIGHT = "Night", EVERYDAY = "Everyday";
    public static final String[] SCENES = {AUTO, PORTRAIT, PET, FOOD, LANDSCAPE, SUNSET, NIGHT, EVERYDAY};

    public static String tip(String scene) {
        switch (scene) {
            case PORTRAIT: return "Portrait: focus on the eyes, and keep the light in front of them, not behind.";
            case PET: return "Pet: crouch to their eye level and wait for them to look at you.";
            case FOOD: return "Food: shoot straight down from above, or low at about 45°.";
            case LANDSCAPE: return "Landscape: include something interesting close to you in the foreground.";
            case SUNSET: return "Sunset: tap the bright sky so it doesn't blow out. Silhouettes look great.";
            case NIGHT: return "Night: brace your elbows on your body or a wall and hold still.";
            default: return "Fill the frame with what you care about and leave out the clutter.";
        }
    }

    private static boolean isFood(String l) {
        if (l == null) return false;
        switch (l) {
            case "banana": case "apple": case "sandwich": case "orange": case "broccoli": case "carrot":
            case "hot dog": case "pizza": case "donut": case "cake": case "bowl": case "cup": case "wine glass": return true;
            default: return false;
        }
    }

    public static final class Box {
        public float x, y, w, h;
        public Box(float x, float y, float w, float h) { this.x = x; this.y = y; this.w = w; this.h = h; }
        public float cx() { return x + w / 2f; }
        public float cy() { return y + h / 2f; }
        public float area() { return Math.max(0, w) * Math.max(0, h); }
        public Box copy() { return new Box(x, y, w, h); }
        public float interArea(Box o) {
            float ix = Math.max(0, Math.min(x + w, o.x + o.w) - Math.max(x, o.x));
            float iy = Math.max(0, Math.min(y + h, o.y + o.h) - Math.max(y, o.y));
            return ix * iy;
        }
        public float iou(Box o) {
            float i = interArea(o);
            float u = area() + o.area() - i;
            return u <= 0 ? 0 : i / u;
        }
        @Override public String toString() { return String.format("[%.2f,%.2f %.2fx%.2f]", x, y, w, h); }
    }

    public static final class Det {
        public final Box box; public final String label; public final float score;
        public Det(Box box, String label, float score) { this.box = box; this.label = label; this.score = score; }
    }

    public static final class Subject {
        public Box box;          // normalised
        public String label;     // "person", "dog", "the light", "your subject"
        public boolean detected; // true = AI object detector, false = saliency
    }

    public static final class Horizon {
        public boolean found;
        public float y;          // normalised y where the line crosses the middle of the view
        public float angleDeg;   // + means the right side is lower
    }

    public static final class Result {
        public Subject subject;  // may be null
        public final Horizon horizon = new Horizon();
        public float clipHi, clipLo, meanL;
        public Box best;         // normalised best frame
        public float score;
        public String note = "";
        public String scene = EVERYDAY;   // the scene used for this result
    }

    private final int gw, gh, n;
    private final float[] lb, ab, bb, tmp, sal, gy;
    private final double[] integ, iL, iA, iB;
    private float salMean;

    public Composer(int gw, int gh) {
        this.gw = gw; this.gh = gh; this.n = gw * gh;
        lb = new float[n]; ab = new float[n]; bb = new float[n]; tmp = new float[n];
        sal = new float[n]; gy = new float[n];
        integ = new double[(gw + 1) * (gh + 1)];
        iL = new double[integ.length]; iA = new double[integ.length]; iB = new double[integ.length];
    }

    public int width() { return gw; }
    public int height() { return gh; }
    public float[] saliencyMap() { return sal; }
    public float[] blurredLuma() { return lb; }

    /**
     * @param L luma 0..255, A = r-g, B = (r+g)/2-b, each gw*gh row-major
     * @param dets AI detections (normalised boxes), may be empty
     * @param aspect wanted frame aspect (width / height), e.g. 0.75 for 3:4
     * @param prev previous best frame (normalised) for stability, or null
     */
    public Result analyze(float[] L, float[] A, float[] B, List<Det> dets, float aspect, Box prev) {
        return analyze(L, A, B, dets, aspect, prev, null);
    }

    /** @param scene a scene from SCENES to force, or null / AUTO to detect it */
    public Result analyze(float[] L, float[] A, float[] B, List<Det> dets, float aspect, Box prev, String scene) {
        Result r = new Result();
        blur(L, lb); blur(A, ab); blur(B, bb);
        exposure(L, r);
        computeSaliency();
        Subject s = pickSubject(dets);
        r.subject = s;
        horizon(r.horizon);
        r.scene = scene == null || AUTO.equals(scene) ? classify(r, s, dets) : scene;
        bestFrame(r, s, dets, aspect, prev);
        r.note = note(r, s);
        return r;
    }

    // ---------- image basics ----------

    private void blur(float[] src, float[] dst) {
        box3(src, tmp, true); box3(tmp, dst, false);
        box3(dst, tmp, true); box3(tmp, dst, false);
    }

    private void box3(float[] s, float[] d, boolean horiz) {
        for (int y = 0; y < gh; y++) {
            for (int x = 0; x < gw; x++) {
                float sum = 0; int c = 0;
                for (int k = -1; k <= 1; k++) {
                    int xx = horiz ? x + k : x, yy = horiz ? y : y + k;
                    if (xx < 0 || yy < 0 || xx >= gw || yy >= gh) continue;
                    sum += s[yy * gw + xx]; c++;
                }
                d[y * gw + x] = sum / c;
            }
        }
    }

    private void exposure(float[] L, Result r) {
        int hi = 0, lo = 0; double sum = 0;
        for (int i = 0; i < n; i++) {
            float v = L[i]; sum += v;
            if (v > 245) hi++; else if (v < 12) lo++;
        }
        r.clipHi = hi / (float) n; r.clipLo = lo / (float) n; r.meanL = (float) (sum / n);
    }

    /** Centre-surround saliency at two scales: how much each spot differs from its neighbourhood. */
    private void computeSaliency() {
        integral(lb, iL); integral(ab, iA); integral(bb, iB);
        int r1 = Math.max(3, gw / 8), r2 = Math.max(6, gw / 4);
        float max = 1e-3f; double sum = 0;
        for (int y = 0; y < gh; y++) for (int x = 0; x < gw; x++) {
            int i = y * gw + x; float v = 0;
            for (int r : new int[]{r1, r2}) {
                int x0 = Math.max(0, x - r), y0 = Math.max(0, y - r), x1 = Math.min(gw, x + r + 1), y1 = Math.min(gh, y + r + 1);
                float a = (x1 - x0) * (y1 - y0);
                float dl = lb[i] - (float) (box(iL, x0, y0, x1, y1) / a);
                float da = (ab[i] - (float) (box(iA, x0, y0, x1, y1) / a)) * 1.6f;
                float db = (bb[i] - (float) (box(iB, x0, y0, x1, y1) / a)) * 1.6f;
                v += (float) Math.sqrt(dl * dl + da * da + db * db);
            }
            sal[i] = v; if (v > max) max = v;
        }
        for (int i = 0; i < n; i++) { sal[i] /= max; sum += sal[i]; }
        salMean = (float) (sum / n);
        integral(sal, integ);
    }

    private void integral(float[] src, double[] dst) {
        int W = gw + 1;
        for (int y = 0; y <= gh; y++) dst[y * W] = 0;
        for (int x = 0; x <= gw; x++) dst[x] = 0;
        for (int y = 1; y <= gh; y++) {
            double row = 0;
            for (int x = 1; x <= gw; x++) {
                row += src[(y - 1) * gw + (x - 1)];
                dst[y * W + x] = dst[(y - 1) * W + x] + row;
            }
        }
    }

    private double box(double[] I, int x0, int y0, int x1, int y1) {
        int W = gw + 1;
        return I[y1 * W + x1] - I[y0 * W + x1] - I[y1 * W + x0] + I[y0 * W + x0];
    }

    /** Sum of saliency inside a rectangle given in grid units (clamped). */
    private double salSum(float x0, float y0, float x1, float y1) {
        int a = clampI(Math.round(x0), 0, gw), b = clampI(Math.round(y0), 0, gh);
        int c = clampI(Math.round(x1), 0, gw), d = clampI(Math.round(y1), 0, gh);
        if (c <= a || d <= b) return 0;
        int W = gw + 1;
        return integ[d * W + c] - integ[b * W + c] - integ[d * W + a] + integ[b * W + a];
    }

    // ---------- subject ----------

    private Subject pickSubject(List<Det> dets) {
        Det best = null; float bestScore = 0;
        if (dets != null) for (Det d : dets) {
            float area = d.box.area();
            if (area < 0.004f || area > 0.9f) continue;
            float s = (float) Math.sqrt(area) * d.score;
            if ("person".equals(d.label)) s *= 1.6f;
            if (isAnimal(d.label)) s *= 1.4f;
            // things right in the middle are usually what you're pointing at
            float dc = (float) Math.hypot(d.box.cx() - 0.5f, d.box.cy() - 0.5f);
            s *= 1.2f - Math.min(0.5f, dc);
            if (s > bestScore) { bestScore = s; best = d; }
        }
        if (best != null) {
            Subject s = new Subject();
            s.box = best.box.copy(); s.label = best.label; s.detected = true;
            return s;
        }
        return salientSubject();
    }

    private static boolean isAnimal(String l) {
        if (l == null) return false;
        switch (l) {
            case "dog": case "cat": case "bird": case "horse": case "sheep": case "cow":
            case "elephant": case "bear": case "zebra": case "giraffe": return true;
            default: return false;
        }
    }

    private int[] queue;
    private byte[] mask;

    private Subject salientSubject() {
        double sum = 0, sq = 0;
        for (int i = 0; i < n; i++) { sum += sal[i]; sq += sal[i] * sal[i]; }
        float mean = (float) (sum / n), sd = (float) Math.sqrt(Math.max(0, sq / n - mean * mean));
        float thr = Math.max(mean + 2f * sd, 0.55f);
        if (mask == null) { mask = new byte[n]; queue = new int[n]; }
        for (int i = 0; i < n; i++) mask[i] = (byte) (sal[i] >= thr ? 1 : 0);
        // best compact blob (by saliency mass); long thin lines are edges, not subjects
        double bestMass = 0; int bx0 = 0, by0 = 0, bx1 = 0, by1 = 0; double bestLum = 0; int bestCount = 0;
        for (int i = 0; i < n; i++) {
            if (mask[i] != 1) continue;
            int head = 0, tail = 0; queue[tail++] = i; mask[i] = 2;
            double mass = 0, lum = 0; int x0 = gw, y0 = gh, x1 = 0, y1 = 0, count = 0;
            while (head < tail) {
                int p = queue[head++]; int px = p % gw, py = p / gw;
                mass += sal[p]; lum += lb[p]; count++;
                if (px < x0) x0 = px; if (px > x1) x1 = px; if (py < y0) y0 = py; if (py > y1) y1 = py;
                if (px > 0 && mask[p - 1] == 1) { mask[p - 1] = 2; queue[tail++] = p - 1; }
                if (px < gw - 1 && mask[p + 1] == 1) { mask[p + 1] = 2; queue[tail++] = p + 1; }
                if (py > 0 && mask[p - gw] == 1) { mask[p - gw] = 2; queue[tail++] = p - gw; }
                if (py < gh - 1 && mask[p + gw] == 1) { mask[p + gw] = 2; queue[tail++] = p + gw; }
            }
            int bw = x1 - x0 + 1, bh = y1 - y0 + 1;
            if (bw > gw * 0.6f && bw > bh * 3) continue;          // horizon-like line
            if (bh > gh * 0.6f && bh > bw * 3) continue;          // pole / wall edge
            if (count < bw * bh * 0.25f) continue;                 // scattered texture
            if (mass > bestMass) { bestMass = mass; bx0 = x0; by0 = y0; bx1 = x1; by1 = y1; bestLum = lum / count; bestCount = count; }
        }
        if (bestCount < 2) return null;
        float blobMean = (float) (bestMass / bestCount);
        if (blobMean / (mean + 1e-3f) < 2.2f) return null;          // nothing stands out
        float area = (bx1 - bx0 + 1) * (by1 - by0 + 1) / (float) n;
        if (area > 0.45f) return null;                              // "subject" is half the scene: not a subject
        Subject s = new Subject();
        s.box = new Box(bx0 / (float) gw, by0 / (float) gh, (bx1 - bx0 + 1) / (float) gw, (by1 - by0 + 1) / (float) gh);
        s.label = bestLum > 200 ? "the light" : "your subject";
        s.detected = false;
        return s;
    }

    // ---------- scene ----------

    /** Guesses what kind of photo this is. */
    public String classify(Result r, Subject s, List<Det> dets) {
        if (r.meanL < 42) return NIGHT;
        if (s != null && s.detected) {
            if ("person".equals(s.label)) return PORTRAIT;
            if (isAnimal(s.label)) return PET;
        }
        int food = 0;
        if (dets != null) for (Det d : dets) if (isFood(d.label)) food++;
        if (food > 0 && (s == null || isFood(s.label) || "dining table".equals(s.label))) return FOOD;
        // warm, bright sky in the top part of the view = sunset / sunrise
        double warm = 0, lum = 0; int cnt = 0;
        for (int y = 0; y < gh * 0.55f; y++) for (int x = 0; x < gw; x++) {
            int i = y * gw + x; warm += ab[i] + bb[i]; lum += lb[i]; cnt++;
        }
        warm /= cnt; lum /= cnt;
        boolean warmSky = warm > 70 && lum > 70;
        if (warmSky && (r.horizon.found || (s != null && "the light".equals(s.label)))) return SUNSET;
        if (r.horizon.found && (s == null || !s.detected || s.box.area() < 0.04f)) return LANDSCAPE;
        return EVERYDAY;
    }

    // ---------- horizon ----------

    private void horizon(Horizon h) {
        for (int y = 0; y < gh; y++) for (int x = 0; x < gw; x++) {
            int i = y * gw + x;
            gy[i] = (y == 0 || y == gh - 1) ? 0 : lb[i + gw] - lb[i - gw];
        }
        double meanAbs = 0;
        for (int i = 0; i < n; i++) meanAbs += Math.abs(gy[i]);
        meanAbs /= n;
        float cx = (gw - 1) / 2f; float best = 0; float bestY = 0, bestAng = 0;
        for (int a = -12; a <= 12; a++) {
            float slope = (float) Math.tan(Math.toRadians(a));
            for (int r = 3; r < gh - 3; r++) {
                float sum = 0; int cnt = 0;
                for (int x = 0; x < gw; x++) {
                    int yy = Math.round(r + slope * (x - cx));
                    if (yy < 1 || yy >= gh - 1) continue;
                    sum += gy[yy * gw + x]; cnt++;
                }
                if (cnt < gw * 0.85f) continue;
                float v = Math.abs(sum) / cnt;
                if (v > best) { best = v; bestY = r; bestAng = a; }
            }
        }
        h.found = best > 5f && best > meanAbs * 3.0;
        h.y = bestY / gh; h.angleDeg = bestAng;
    }

    // ---------- frame search ----------

    private static final float[] SCALES = {1.0f, 0.9f, 0.8f, 0.7f, 0.62f, 0.55f, 0.48f, 0.42f};

    private void bestFrame(Result r, Subject s, List<Det> dets, float aspect, Box prevNorm) {
        float maxH = Math.min(gh, gw / aspect), maxW = maxH * aspect;
        Box subj = s == null ? null : toGrid(s.box);
        Box prev = prevNorm == null ? null : toGrid(prevNorm);
        float horizSlope = (float) Math.tan(Math.toRadians(r.horizon.angleDeg));
        float horizY = r.horizon.y * gh;
        float cxView = (gw - 1) / 2f;
        double globalMean = salMean + 1e-4;

        float bestScore = -1; Box best = null;
        Box f = new Box(0, 0, 0, 0);
        for (float sc : SCALES) {
            float fw = maxW * sc, fh = maxH * sc;
            int nx = fw >= gw - 0.5f ? 1 : 13, ny = fh >= gh - 0.5f ? 1 : 15;
            for (int iy = 0; iy < ny; iy++) for (int ix = 0; ix < nx; ix++) {
                f.w = fw; f.h = fh;
                f.x = nx == 1 ? (gw - fw) / 2f : (gw - fw) * ix / (nx - 1);
                f.y = ny == 1 ? (gh - fh) / 2f : (gh - fh) * iy / (ny - 1);
                float score = scoreFrame(f, sc, subj, s, dets, horizY, horizSlope, cxView, r.horizon.found, globalMean, r.scene);
                if (prev != null) score += 0.08f * f.iou(prev);
                if (score > bestScore) { bestScore = score; best = f.copy(); }
            }
        }
        r.score = bestScore;
        r.best = best == null ? null : new Box(best.x / gw, best.y / gh, best.w / gw, best.h / gh);
    }

    private float scoreFrame(Box f, float sc, Box subj, Subject s, List<Det> dets, float horizY, float horizSlope,
                             float cxView, boolean hasHorizon, double globalMean, String scene) {
        float sHor = 0.5f;
        if (hasHorizon) {
            float yh = horizY + horizSlope * (f.cx() - cxView);
            float v = (yh - f.y) / f.h;
            if (v > 0.04f && v < 0.96f) {
                // sunsets: horizon low, so the sky gets two thirds
                sHor = SUNSET.equals(scene) ? Math.max(gauss(v - 2f / 3, 0.07f), 0.5f * gauss(v - 1f / 3, 0.07f))
                        : Math.max(gauss(v - 1f / 3, 0.07f), gauss(v - 2f / 3, 0.07f));
                if (Math.abs(v - 0.5f) < 0.07f) sHor *= 0.3f;   // horizon through the middle
            } else sHor = 0.35f;
        }

        // saliency on the frame's outer band = stuff poking in from the edges
        float t = 0.07f * Math.min(f.w, f.h);
        double total = salSum(f.x, f.y, f.x + f.w, f.y + f.h);
        double inner = salSum(f.x + t, f.y + t, f.x + f.w - t, f.y + f.h - t);
        double bandArea = f.area() - (f.w - 2 * t) * (f.h - 2 * t);
        if (subj != null) {   // the subject touching the band is fine, only penalise everything else
            Box band = new Box(f.x, f.y, f.w, f.h);
            float overlap = subj.interArea(band) - subj.interArea(new Box(f.x + t, f.y + t, f.w - 2 * t, f.h - 2 * t));
            bandArea -= Math.max(0, overlap);
        }
        double bandMean = bandArea > 1 ? (total - inner) / Math.max(1, bandArea) : 0;
        float sEdge = clamp(1.25f - (float) (bandMean / globalMean) * 0.5f, 0, 1);
        float interest = clamp((float) ((total / f.area()) / globalMean) * 0.6f, 0, 1);

        // cutting other detected objects in half looks bad
        float cutPenalty = 0;
        if (dets != null) for (Det d : dets) {
            Box b = toGrid(d.box);
            if (subj != null && b.iou(subj) > 0.6f) continue;
            float in = b.interArea(f) / Math.max(1e-3f, b.area());
            if (in > 0.15f && in < 0.85f) cutPenalty += 0.06f * d.score;
        }

        boolean wide = LANDSCAPE.equals(scene) || NIGHT.equals(scene);   // keep it wide: more scene, less shake
        if (subj == null) {
            return 0.36f * sHor + 0.24f * sEdge + 0.2f * interest + (wide ? 0.32f : 0.2f) * sc - cutPenalty;
        }

        float inside = subj.interArea(f) / Math.max(1e-3f, subj.area());
        float u = (subj.cx() - f.x) / f.w, v = (subj.cy() - f.y) / f.h;
        float dThird = Float.MAX_VALUE;
        for (float px : new float[]{1f / 3, 2f / 3}) for (float py : new float[]{1f / 3, 2f / 3})
            dThird = Math.min(dThird, (float) Math.hypot(u - px, v - py));
        float sThird = gauss(dThird, 0.09f);
        float sCenter = gauss((float) Math.hypot(u - 0.5f, v - 0.5f), 0.08f);
        boolean big = subj.w / f.w > 0.5f || subj.h / f.h > 0.62f;
        float sPos = big ? Math.max(sCenter, 0.6f * sThird) : Math.max(sThird, 0.55f * sCenter);
        if (FOOD.equals(scene)) sPos = Math.max(sCenter, 0.8f * sThird);   // food: centred or thirds both work
        if (PORTRAIT.equals(scene) || "person".equals(s.label)) {
            // eyes on the upper third line: the head sits ~12% down the person's box
            float eyes = (subj.y + subj.h * 0.12f - f.y) / f.h;
            float sEyes = gauss(eyes - 1f / 3, 0.1f);
            sPos = 0.55f * sPos + 0.45f * sEyes;
        }

        float occ = subj.interArea(f) / f.area();
        float target = !s.detected ? 0.05f : PORTRAIT.equals(scene) ? 0.24f : FOOD.equals(scene) ? 0.38f
                : PET.equals(scene) ? 0.22f : 0.16f;
        float sSize = gauss((float) Math.log(Math.max(1e-4f, occ) / target), 0.95f);

        float m = Math.min(Math.min(subj.x - f.x, f.x + f.w - subj.x - subj.w),
                Math.min(subj.y - f.y, f.y + f.h - subj.y - subj.h)) / Math.min(f.w, f.h);
        float sMargin = m >= 0.04f ? 1f : clamp(m / 0.04f, 0, 1);

        float score = 0.34f * sPos + 0.18f * sSize + 0.12f * sMargin + (LANDSCAPE.equals(scene) || SUNSET.equals(scene) ? 0.2f : 0.14f) * sHor
                + 0.10f * sEdge + (wide ? 0.2f : 0.12f) * sc - cutPenalty;
        if (inside < 0.97f) score *= inside * inside * inside * 0.5f;
        return score;
    }

    // ---------- the note ----------

    private String note(Result r, Subject s) {
        StringBuilder sb = new StringBuilder();
        Box f = r.best;
        if (f != null && s != null) {
            float u = (s.box.cx() - f.x) / f.w, v = (s.box.cy() - f.y) / f.h;
            if ("person".equals(s.label)) v = (s.box.y + s.box.h * 0.12f - f.y) / f.h;   // talk about the eyes
            String name = s.detected ? cap(s.label) : (s.label.equals("the light") ? "The light" : "Your subject");
            boolean centered = Math.abs(u - 0.5f) < 0.1f && Math.abs(v - 0.5f) < 0.1f;
            if (centered) sb.append(name).append(" dead centre, strong and simple.");
            else {
                String hz = u < 0.45f ? "left" : u > 0.55f ? "right" : "middle";
                String vt = v < 0.45f ? "upper" : v > 0.55f ? "lower" : "";
                sb.append(name).append(" on the ");
                if (!vt.isEmpty() && !hz.equals("middle")) sb.append(vt).append("-").append(hz).append(" third");
                else if (!hz.equals("middle")) sb.append(hz).append(" third");
                else sb.append(vt).append(" third");
                sb.append(", with room to breathe.");
            }
        } else if (f != null) {
            sb.append("No clear subject, so the frame balances the scene.");
        }
        if (r.horizon.found && f != null) {
            float yh = (r.horizon.y - f.y) / f.h;
            if (yh > 0.2f && yh < 0.45f) sb.append(" Horizon high: the ground leads in.");
            else if (yh > 0.55f && yh < 0.8f) sb.append(" Horizon low: big sky.");
        }
        if (r.clipHi > 0.06f) sb.append(" Bright areas are blowing out.");
        else if (r.meanL < 45) sb.append(" It's dark, so hold still.");
        return sb.toString().trim();
    }

    // ---------- helpers ----------

    private Box toGrid(Box b) { return new Box(b.x * gw, b.y * gh, b.w * gw, b.h * gh); }
    private static float gauss(float d, float s) { return (float) Math.exp(-(d * d) / (s * s)); }
    private static float clamp(float v, float a, float b) { return v < a ? a : Math.min(v, b); }
    private static int clampI(int v, int a, int b) { return v < a ? a : Math.min(v, b); }
    private static String cap(String s) { return s == null || s.isEmpty() ? "Subject" : Character.toUpperCase(s.charAt(0)) + s.substring(1); }
}
