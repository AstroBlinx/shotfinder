package com.luka.shotfinder;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;

import com.luka.shotfinder.engine.Editor;

import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Random;

/** Film looks, frames and saving to the gallery. */
public final class PhotoFinisher {

    /** 0 = untouched original, 1 = pro edit only, 2+ = pro edit + a film look. */
    public static final String[] LOOKS = {"Original", "Auto Pro", "Warm 400", "Night 1600", "Faded", "Mono", "Vivid"};
    public static final String[] FRAMES = {"None", "Gallery", "Instant", "Date stamp"};

    private PhotoFinisher() { }

    /** Returns a new mutable bitmap: straighten + pro edit (unless Original) + film look + frame. */
    public static Bitmap finish(Bitmap src, Editor.Params edit, int look, int frameStyle) {
        Bitmap b = src;
        boolean owned = false;
        if (look > 0 && edit != null) {
            if (Math.abs(edit.straighten) > 0.05f) { b = straighten(b, edit.straighten); owned = true; }
            Bitmap e = proEdit(b, edit);
            if (owned) b.recycle();
            b = e; owned = true;
        }
        if (look >= 2) {
            Bitmap f = applyLook(b, look - 1);
            if (owned) b.recycle();
            b = f; owned = true;
        }
        if (!owned) b = b.copy(Bitmap.Config.ARGB_8888, true);
        return applyFrame(b, frameStyle);
    }

    /** Auto pro-edit settings for a photo, tuned for its scene, with the horizon fix pre-filled. */
    public static Editor.Params autoParams(Bitmap src, String scene, float roll) {
        int sw = 256, sh = Math.max(1, Math.round(256f * src.getHeight() / src.getWidth()));
        Bitmap small = Bitmap.createScaledBitmap(src, sw, sh, true);
        int[] px = new int[sw * sh];
        small.getPixels(px, 0, sw, 0, 0, sw, sh);
        if (small != src) small.recycle();
        Editor.Params p = Editor.auto(px, sw, sh);
        Editor.forScene(p, scene);
        // phone rolled clockwise by r degrees -> scene tilted the other way -> rotate the photo clockwise by r
        if (!Float.isNaN(roll) && Math.abs(roll) > 0.7f && Math.abs(roll) < 6f) p.straighten = roll;
        return p;
    }

    /** Rotates by deg (clockwise) and crops in so no empty corners show. Same size out. */
    public static Bitmap straighten(Bitmap src, float deg) {
        int w = src.getWidth(), h = src.getHeight();
        float s = Editor.straightenScale(w, h, deg);
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        c.translate(w / 2f, h / 2f);
        c.rotate(deg);
        c.scale(1f / s, 1f / s);
        c.drawBitmap(src, -w / 2f, -h / 2f, new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG));
        return out;
    }

    private static Bitmap proEdit(Bitmap src, Editor.Params p) {
        int w = src.getWidth(), h = src.getHeight();
        int sw = 256, sh = Math.max(1, Math.round(256f * h / w));
        Bitmap small = Bitmap.createScaledBitmap(src, sw, sh, true);
        int[] spx = new int[sw * sh];
        small.getPixels(spx, 0, sw, 0, 0, sw, sh);
        if (small != src) small.recycle();
        Editor e = new Editor(p, w, h);
        e.buildBase(spx, sw, sh);
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        int[] a = new int[w], c = new int[w], b = new int[w], o = new int[w];
        src.getPixels(c, 0, w, 0, 0, w, 1);
        System.arraycopy(c, 0, a, 0, w);
        for (int y = 0; y < h; y++) {
            if (y + 1 < h) src.getPixels(b, 0, w, 0, y + 1, w, 1); else System.arraycopy(c, 0, b, 0, w);
            e.processRow(a, c, b, y, o);
            out.setPixels(o, 0, w, 0, y, w, 1);
            int[] t = a; a = c; c = b; b = t;   // slide the three-row window down
        }
        return out;
    }

    private static Bitmap applyLook(Bitmap src, int look) {
        int w = src.getWidth(), h = src.getHeight();
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        int[] lr = new int[256], lg = new int[256], lb = new int[256];
        float sat; float grain; float vignette;
        boolean mono = false;
        for (int i = 0; i < 256; i++) {
            float x = i / 255f, r = x, g = x, bl = x;
            switch (look) {
                case 1: // Warm 400: soft contrast, golden mids, lifted shadows
                    x = curve(x, 0.12f); r = lift(x, 0.04f) * 1.05f; g = lift(x, 0.03f) * 1.0f; bl = lift(x, 0.05f) * 0.88f; break;
                case 2: // Night 1600: punchy contrast, teal shadows, warm highlights
                    x = curve(x, 0.3f); r = x * (0.92f + 0.12f * x); g = x * (0.98f + 0.04f * x); bl = lift(x, 0.06f) * (1.08f - 0.16f * x); break;
                case 3: // Faded: matte blacks, gentle highlights
                    x = curve(x, -0.05f); r = lift(x, 0.12f) * 0.97f; g = lift(x, 0.11f) * 0.97f; bl = lift(x, 0.13f) * 0.95f; break;
                case 4: // Mono
                    r = g = bl = curve(x, 0.25f); break;
                case 5: // Vivid
                    r = g = bl = curve(x, 0.2f); break;
            }
            lr[i] = clamp(r); lg[i] = clamp(g); lb[i] = clamp(bl);
        }
        switch (look) {
            case 1: sat = 0.92f; grain = 7; vignette = 0.18f; break;
            case 2: sat = 0.85f; grain = 16; vignette = 0.28f; break;
            case 3: sat = 0.78f; grain = 5; vignette = 0.1f; break;
            case 4: sat = 0f; grain = 11; vignette = 0.22f; mono = true; break;
            default: sat = 1.25f; grain = 0; vignette = 0.12f;
        }
        int[] row = new int[w];
        Random rnd = new Random(42);
        float cx = w / 2f, cy = h / 2f, maxD = (float) Math.hypot(cx, cy);
        for (int y = 0; y < h; y++) {
            src.getPixels(row, 0, w, 0, y, w, 1);
            for (int x = 0; x < w; x++) {
                int p = row[x];
                int r = (p >> 16) & 0xff, g = (p >> 8) & 0xff, b = p & 0xff;
                float lum = 0.299f * r + 0.587f * g + 0.114f * b;
                if (mono) { r = g = b = (int) lum; }
                else {
                    r = clamp255(lum + (r - lum) * sat); g = clamp255(lum + (g - lum) * sat); b = clamp255(lum + (b - lum) * sat);
                }
                float rr = lr[r], gg = lg[g], bb = lb[b];
                if (vignette > 0) {
                    float d = (float) Math.hypot(x - cx, y - cy) / maxD;
                    float v = 1 - vignette * d * d;
                    rr *= v; gg *= v; bb *= v;
                }
                if (grain > 0) {
                    float n = (float) rnd.nextGaussian() * grain;
                    rr += n; gg += n; bb += n;
                }
                row[x] = 0xff000000 | (clamp255(rr) << 16) | (clamp255(gg) << 8) | clamp255(bb);
            }
            out.setPixels(row, 0, w, 0, y, w, 1);
        }
        return out;
    }

    private static Bitmap applyFrame(Bitmap b, int style) {
        if (style == 0) return b;
        int w = b.getWidth(), h = b.getHeight(), s = Math.min(w, h);
        if (style == 3) {
            Canvas c = new Canvas(b);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
            p.setTextSize(s * 0.045f);
            p.setColor(0xFFFF8A1E);
            p.setShadowLayer(s * 0.012f, 0, 0, 0xCCFF5A00);
            String t = new SimpleDateFormat("''yy  MM  dd", Locale.US).format(new Date());
            float tw = p.measureText(t);
            c.drawText(t, w - tw - s * 0.06f, h - s * 0.06f, p);
            return b;
        }
        int side = Math.round(s * (style == 1 ? 0.07f : 0.05f));
        int bottom = style == 2 ? Math.round(s * 0.22f) : side;
        Bitmap out = Bitmap.createBitmap(w + side * 2, h + side + bottom, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        c.drawColor(style == 1 ? Color.WHITE : 0xFFF6F3EC);
        c.drawBitmap(b, side, side, null);
        b.recycle();
        return out;
    }

    public static Uri save(ContentResolver cr, Bitmap b) throws Exception {
        String name = "Shotfinder_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".jpg";
        ContentValues v = new ContentValues();
        v.put(MediaStore.Images.Media.DISPLAY_NAME, name);
        v.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
        v.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Shotfinder");
        v.put(MediaStore.Images.Media.IS_PENDING, 1);
        Uri uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
        if (uri == null) throw new IllegalStateException("Could not create the photo");
        try (OutputStream os = cr.openOutputStream(uri)) {
            if (os == null) throw new IllegalStateException("Could not open the photo for writing");
            b.compress(Bitmap.CompressFormat.JPEG, 94, os);
        }
        v.clear();
        v.put(MediaStore.Images.Media.IS_PENDING, 0);
        cr.update(uri, v, null, null);
        return uri;
    }

    private static float curve(float x, float amt) {   // S-curve (amt > 0) or flattening (amt < 0)
        float s = x * x * (3 - 2 * x);
        return x + (s - x) * amt * 2.2f;
    }
    private static float lift(float x, float black) { return black + x * (1 - black); }
    private static int clamp(float v) { return Math.max(0, Math.min(255, Math.round(v * 255))); }
    private static int clamp255(float v) { return v < 0 ? 0 : v > 255 ? 255 : (int) v; }
}
