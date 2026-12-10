package com.luka.shotfinder.engine;

/**
 * Pro photo edit on ARGB int pixels (pure Java, no Android types).
 *
 * Pipeline per pixel: white balance -> levels -> exposure -> local tone (shadows, highlights,
 * contrast on a blurred "base" layer, so it works by region like a pro editor) -> clarity ->
 * sharpening -> warmth -> vibrance/saturation (skin protected).
 *
 * The base layer is a fixed 64-wide grid, and sharpening only looks at neighbouring pixels scaled
 * to a fraction of the image, so a 1200px preview and the full-size save look the same.
 */
public final class Editor {

    public static final class Params {
        public float wbR = 1, wbG = 1, wbB = 1;     // white-balance gains (auto)
        public float black = 0, white = 1;          // levels (auto)
        public float exposure;                      // EV, -2..2
        public float contrast;                      // -1..1
        public float highlights;                    // -1..1 (negative recovers)
        public float shadows;                       // -1..1 (positive lifts)
        public float warmth;                        // -1..1
        public float saturation;                    // -1..1
        public float vibrance;                      // 0..1
        public float clarity;                       // -1..1
        public float sharpen;                       // 0..1
        public float straighten;                    // degrees, applied by the caller

        public Params copy() {
            Params p = new Params();
            p.wbR = wbR; p.wbG = wbG; p.wbB = wbB; p.black = black; p.white = white;
            p.exposure = exposure; p.contrast = contrast; p.highlights = highlights; p.shadows = shadows;
            p.warmth = warmth; p.saturation = saturation; p.vibrance = vibrance; p.clarity = clarity;
            p.sharpen = sharpen; p.straighten = straighten;
            return p;
        }

        @Override public String toString() {
            return String.format("wb(%.2f,%.2f,%.2f) lv(%.3f..%.3f) ev=%.2f con=%.2f hi=%.2f sh=%.2f warm=%.2f sat=%.2f vib=%.2f clar=%.2f sharp=%.2f",
                    wbR, wbG, wbB, black, white, exposure, contrast, highlights, shadows, warmth, saturation, vibrance, clarity, sharpen);
        }
    }

    // ---------------- auto ----------------

    /** Works out a pro edit from a small copy of the photo (about 256px wide is plenty). */
    public static Params auto(int[] px, int w, int h) {
        Params p = new Params();
        int n = w * h;

        // White balance: grey-world on mid-tones, damped. Warm scenes (sunsets, candlelight) keep their warmth.
        double sr = 0, sg = 0, sb = 0, cnt = 0;
        for (int i = 0; i < n; i++) {
            int c = px[i];
            float r = (c >> 16 & 255) / 255f, g = (c >> 8 & 255) / 255f, b = (c & 255) / 255f;
            float l = 0.2126f * r + 0.7152f * g + 0.0722f * b;
            if (l < 0.12f || l > 0.92f) continue;
            float sat = Math.max(r, Math.max(g, b)) - Math.min(r, Math.min(g, b));
            float wgt = 1f - Math.min(1f, sat * 1.5f);   // trust greyish pixels most
            sr += r * wgt; sg += g * wgt; sb += b * wgt; cnt += wgt;
        }
        if (cnt > n * 0.02) {
            float mr = (float) (sr / cnt), mg = (float) (sg / cnt), mb = (float) (sb / cnt);
            float grey = (mr + mg + mb) / 3f;
            float warmRatio = mr / Math.max(1e-3f, mb);
            float strength = warmRatio > 1.45f ? 0.2f : warmRatio < 0.8f ? 0.65f : 0.5f;
            p.wbR = clamp(1 + (grey / mr - 1) * strength, 0.85f, 1.2f);
            p.wbG = clamp(1 + (grey / mg - 1) * strength, 0.9f, 1.1f);
            p.wbB = clamp(1 + (grey / mb - 1) * strength, 0.85f, 1.2f);
        }

        // Levels + exposure from the luminance histogram after white balance.
        int[] hist = new int[256], histMax = new int[256];
        for (int i = 0; i < n; i++) {
            int c = px[i];
            float r = (c >> 16 & 255) * p.wbR, g = (c >> 8 & 255) * p.wbG, b = (c & 255) * p.wbB;
            int l = Math.min(255, Math.max(0, Math.round(0.2126f * r + 0.7152f * g + 0.0722f * b)));
            hist[l]++;
            histMax[Math.min(255, Math.max(0, Math.round(Math.max(r, Math.max(g, b)))))]++;
        }
        // white point from the brightest channel, so saturated colours (red skies) never clip
        float lo = pct(hist, n, 0.004f) / 255f, hi = pct(histMax, n, 0.997f) / 255f;
        p.black = Math.min(0.06f, lo * 0.8f);
        p.white = Math.max(0.62f, Math.min(1f, hi + 0.03f));
        float med = (pct(hist, n, 0.5f) / 255f - p.black) / (p.white - p.black);
        float ev = (float) (Math.log(0.45f / Math.max(0.02f, med)) / Math.log(2)) * 0.65f;
        p.exposure = Math.abs(ev) < 0.1f ? 0 : clamp(ev, -0.6f, 1.2f);

        float clipped = 0, dark = 0;
        for (int i = 250; i < 256; i++) clipped += hist[i];
        for (int i = 0; i < 20; i++) dark += hist[i];
        clipped /= n; dark /= n;
        p.highlights = -clamp(clipped * 10f, 0f, 0.7f) - 0.1f;
        p.shadows = clamp(dark * 3f, 0f, 0.55f) + 0.1f;

        // Flat images get some contrast; punchy ones are left alone.
        double mean = 0, sq = 0;
        for (int i = 0; i < 256; i++) { mean += i * (double) hist[i]; sq += i * (double) i * hist[i]; }
        mean /= n; double sd = Math.sqrt(Math.max(0, sq / n - mean * mean)) / 255.0;
        p.contrast = sd < 0.16 ? 0.25f : sd < 0.22 ? 0.12f : 0f;

        p.vibrance = 0.25f;
        p.clarity = 0.2f;
        p.sharpen = 0.35f;
        return p;
    }

    /** Nudges an auto edit toward what suits each kind of photo. Scene names match Composer.SCENES. */
    public static void forScene(Params p, String scene) {
        if (scene == null) return;
        switch (scene) {
            case "Portrait":   // soft and flattering: no gritty clarity, a little warmth
                p.clarity = 0f; p.sharpen = 0.2f; p.warmth += 0.08f; p.vibrance = 0.15f; p.shadows += 0.05f; break;
            case "Pet":        // crisp fur and eyes
                p.clarity = 0.3f; p.sharpen = 0.5f; p.vibrance = 0.2f; break;
            case "Food":       // warm, rich and appetising
                p.warmth += 0.12f; p.saturation += 0.12f; p.contrast += 0.1f; p.clarity = 0.15f; p.vibrance = 0.3f; break;
            case "Landscape":  // depth and colour
                p.vibrance = 0.4f; p.clarity = 0.35f; p.highlights -= 0.15f; p.sharpen = 0.4f; break;
            case "Sunset":     // keep the glow, save the sky
                p.warmth += 0.1f; p.vibrance = 0.35f; p.highlights -= 0.2f; p.shadows += 0.1f; break;
            case "Night":      // don't amplify noise
                p.sharpen = 0.12f; p.clarity = 0.05f; p.highlights -= 0.25f; p.exposure = Math.min(p.exposure, 0.6f); break;
            default: break;
        }
        p.contrast = clamp(p.contrast, -1, 1); p.highlights = clamp(p.highlights, -1, 1); p.shadows = clamp(p.shadows, -1, 1);
    }

    private static float pct(int[] hist, int n, float q) {
        long target = (long) (n * q), acc = 0;
        for (int i = 0; i < 256; i++) { acc += hist[i]; if (acc >= target) return i; }
        return 255;
    }

    // ---------------- apply ----------------

    public static final int BASE_W = 64;

    private final Params p;
    private final int w, h;
    private float[] base; private int bw, bh;
    private final float expGain;

    public Editor(Params p, int w, int h) {
        this.p = p; this.w = w; this.h = h;
        this.expGain = (float) Math.pow(2, p.exposure / 1.6);
    }

    /** Build the blurred base layer from a small copy of the same image (any size, same aspect). */
    public void buildBase(int[] small, int sw, int sh) {
        bw = BASE_W; bh = Math.max(4, Math.round(BASE_W * h / (float) w));
        float[] g = new float[bw * bh];
        for (int y = 0; y < bh; y++) for (int x = 0; x < bw; x++) {
            int sx = Math.min(sw - 1, (int) ((x + 0.5f) * sw / bw)), sy = Math.min(sh - 1, (int) ((y + 0.5f) * sh / bh));
            g[y * bw + x] = preLum(small[sy * sw + sx]);
        }
        float[] t = new float[g.length];
        int r = 3; // ~5% of the width: big enough to act by region, small enough to avoid halos
        for (int pass = 0; pass < 2; pass++) {
            boxBlur(g, t, bw, bh, r, true);
            boxBlur(t, g, bw, bh, r, false);
        }
        base = g;
    }

    private static void boxBlur(float[] s, float[] d, int w, int h, int r, boolean horiz) {
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
            float sum = 0; int c = 0;
            for (int k = -r; k <= r; k++) {
                int xx = horiz ? x + k : x, yy = horiz ? y : y + k;
                if (xx < 0 || yy < 0 || xx >= w || yy >= h) continue;
                sum += s[yy * w + xx]; c++;
            }
            d[y * w + x] = sum / c;
        }
    }

    /** Luminance after white balance, levels and exposure. */
    private float preLum(int c) {
        float r = pre((c >> 16 & 255) / 255f * p.wbR), g = pre((c >> 8 & 255) / 255f * p.wbG), b = pre((c & 255) / 255f * p.wbB);
        return 0.2126f * r + 0.7152f * g + 0.0722f * b;
    }

    private float pre(float v) {
        v = (v - p.black) / (p.white - p.black);
        return v * expGain;
    }

    private float baseAt(int x, int y) {
        float fx = (x + 0.5f) * bw / w - 0.5f, fy = (y + 0.5f) * bh / h - 0.5f;
        int x0 = (int) Math.floor(fx), y0 = (int) Math.floor(fy);
        float ax = fx - x0, ay = fy - y0;
        int x1 = Math.min(bw - 1, Math.max(0, x0 + 1)), y1 = Math.min(bh - 1, Math.max(0, y0 + 1));
        x0 = Math.min(bw - 1, Math.max(0, x0)); y0 = Math.min(bh - 1, Math.max(0, y0));
        float a = base[y0 * bw + x0], b = base[y0 * bw + x1], c = base[y1 * bw + x0], d = base[y1 * bw + x1];
        return (a * (1 - ax) + b * ax) * (1 - ay) + (c * (1 - ax) + d * ax) * ay;
    }

    /** Global + local tone curve applied to the base layer. */
    private float tone(float t) {
        float hw = smooth(0.45f, 1.0f, t), sw = 1f - smooth(0.0f, 0.55f, t);
        t += p.highlights * 0.25f * hw * (p.highlights < 0 ? t : (1 - t));
        t += p.shadows * 0.22f * sw;
        if (p.contrast >= 0) t = t + (smooth(0, 1, clamp(t, 0, 1)) - t) * p.contrast;
        else t = t + ((0.5f + (t - 0.5f) * 0.6f) - t) * -p.contrast;
        return shoulder(t);
    }

    /** Soft roll-off instead of hard clipping. */
    private static float shoulder(float t) {
        if (t <= 0.82f) return Math.max(0, t);
        float k = (t - 0.82f) / 0.18f;
        return 0.82f + 0.18f * (float) (1 - Math.exp(-k * 1.15)) / (float) (1 - Math.exp(-1.15));
    }

    /**
     * Processes one row. above/cur/below are the source rows (for sharpening); pass cur again at the edges.
     */
    public void processRow(int[] above, int[] cur, int[] below, int y, int[] out) {
        // sharpen radius in pixels scales with the image so preview and full size match
        int sr = Math.max(1, Math.round(w / 1800f));
        float sharpAmt = p.sharpen * 0.9f;
        float clarity = p.clarity * 0.9f;
        for (int x = 0; x < w; x++) {
            int c = cur[x];
            float r = pre((c >> 16 & 255) / 255f * p.wbR), g = pre((c >> 8 & 255) / 255f * p.wbG), b = pre((c & 255) / 255f * p.wbB);
            float L = 0.2126f * r + 0.7152f * g + 0.0722f * b;
            float B = baseAt(x, y);
            float Lt = tone(B) + (L - B) * (1 + clarity);
            if (sharpAmt > 0) {
                int xl = Math.max(0, x - sr), xr = Math.min(w - 1, x + sr);
                float n = (preLum(cur[xl]) + preLum(cur[xr]) + preLum(above[x]) + preLum(below[x])) * 0.25f;
                Lt += (L - n) * sharpAmt;
            }
            // move colour to the new luminance: half by ratio (keeps colour), half by offset (keeps noise down)
            float ratio = clamp(Lt / Math.max(1e-3f, L), 0.25f, 3.5f);
            float d = Lt - L;
            r = 0.5f * (r * ratio) + 0.5f * (r + d);
            g = 0.5f * (g * ratio) + 0.5f * (g + d);
            b = 0.5f * (b * ratio) + 0.5f * (b + d);

            if (p.warmth != 0) { r *= 1 + 0.08f * p.warmth; b *= 1 - 0.08f * p.warmth; }

            float l2 = 0.2126f * r + 0.7152f * g + 0.0722f * b;
            float mx = Math.max(r, Math.max(g, b)), mn = Math.min(r, Math.min(g, b));
            float sat = mx - mn;
            boolean skin = r > g && g > b && sat > 0.05f && sat < 0.5f && (r - g) < (g - b) * 2.5f;
            float vib = p.vibrance * (1 - Math.min(1, sat * 1.6f)) * (skin ? 0.35f : 1f);
            float k = (1 + p.saturation * 0.7f) * (1 + vib * 0.8f);
            r = l2 + (r - l2) * k; g = l2 + (g - l2) * k; b = l2 + (b - l2) * k;

            out[x] = 0xff000000 | (to8(r) << 16) | (to8(g) << 8) | to8(b);
        }
    }

    /** Convenience for small images / tests: whole array in, whole array out. */
    public static int[] applyAll(int[] px, int w, int h, Params p) {
        Editor e = new Editor(p, w, h);
        e.buildBase(px, w, h);
        int[] out = new int[w * h];
        int[] a = new int[w], c = new int[w], b = new int[w], o = new int[w];
        for (int y = 0; y < h; y++) {
            System.arraycopy(px, Math.max(0, y - 1) * w, a, 0, w);
            System.arraycopy(px, y * w, c, 0, w);
            System.arraycopy(px, Math.min(h - 1, y + 1) * w, b, 0, w);
            e.processRow(a, c, b, y, o);
            System.arraycopy(o, 0, out, y * w, w);
        }
        return out;
    }

    /** Largest same-aspect crop scale after rotating a w x h image by deg. */
    public static float straightenScale(int w, int h, float deg) {
        double t = Math.toRadians(Math.abs(deg)), c = Math.cos(t), s = Math.sin(t);
        double a = w / (w * c + h * s), b = h / (w * s + h * c);
        return (float) Math.min(a, b);
    }

    private static int to8(float v) { int i = Math.round(v * 255f); return i < 0 ? 0 : i > 255 ? 255 : i; }
    private static float smooth(float a, float b, float x) { float t = clamp((x - a) / (b - a), 0, 1); return t * t * (3 - 2 * t); }
    private static float clamp(float v, float a, float b) { return v < a ? a : Math.min(v, b); }
}
