package com.luka.shotfinder;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;

import com.google.mediapipe.framework.image.BitmapImageBuilder;
import com.google.mediapipe.tasks.components.containers.Category;
import com.google.mediapipe.tasks.components.containers.Detection;
import com.google.mediapipe.tasks.core.BaseOptions;
import com.google.mediapipe.tasks.vision.core.RunningMode;
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector;
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetectorResult;
import com.luka.shotfinder.engine.Composer;
import com.luka.shotfinder.engine.Tracker;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/** Runs on the camera's analysis thread: samples the viewfinder, runs the AI, tracks motion. */
public final class FrameAnalyzer implements ImageAnalysis.Analyzer {

    /** Everything the UI needs for one frame. Immutable once posted. */
    public static final class State {
        public Composer.Subject subject;
        public Composer.Horizon horizon;
        public Composer.Box suggestion;   // live best frame (normalised)
        public Composer.Box locked;       // locked frame (normalised), null when not locked
        public String note = "";
        public float clipHi, meanL;
        public boolean aiReady;
        public String scene = Composer.EVERYDAY;
        public boolean sceneAuto = true;
    }

    public interface Listener { void onState(State s); }

    private static final String TAG = "Shotfinder";
    private static final int GW = 72;

    private final Listener listener;
    private ObjectDetector detector;
    private volatile boolean aiReady;

    private Composer composer;
    private Tracker tracker;
    private int gh;
    private float[] L, A, B, T;
    private float viewAspect = 0.5f;   // view width / height

    private final Object lock = new Object();
    private Composer.Box locked;        // guarded by lock
    private float pendingScale = 1f;    // zoom applied by the UI, guarded by lock
    private volatile float aspect = 0.75f;
    private volatile boolean paused, resetTracker;
    private volatile String forcedScene;          // null = detect automatically
    private String shownScene = Composer.EVERYDAY, candScene = Composer.EVERYDAY;
    private int candCount;

    private List<Composer.Det> dets = new ArrayList<>();
    private long lastDetect, lastCompose, ignoreMotionUntil;
    private volatile Composer.Box suggestion;
    private Composer.Result lastResult;

    public FrameAnalyzer(Context ctx, Listener listener) {
        this.listener = listener;
        Context app = ctx.getApplicationContext();
        new Thread(() -> {
            try {
                ObjectDetector.ObjectDetectorOptions opts = ObjectDetector.ObjectDetectorOptions.builder()
                        .setBaseOptions(BaseOptions.builder().setModelAssetPath("efficientdet_lite0.tflite").build())
                        .setRunningMode(RunningMode.IMAGE)
                        .setMaxResults(6)
                        .setScoreThreshold(0.35f)
                        .build();
                detector = ObjectDetector.createFromOptions(app, opts);
                aiReady = true;
            } catch (Throwable t) {
                Log.w(TAG, "Object detector unavailable, using saliency only", t);
            }
        }, "ai-loader").start();
    }

    public void setViewAspect(float a) { if (a > 0) viewAspect = a; }
    public void setAspect(float a) { aspect = a; suggestion = null; }
    public void setPaused(boolean p) { paused = p; }
    public void setScene(String scene) { forcedScene = scene == null || Composer.AUTO.equals(scene) ? null : scene; suggestion = null; }

    public void lock(Composer.Box b) {
        synchronized (lock) { locked = b == null ? null : b.copy(); pendingScale = 1f; }
        resetTracker = true;
    }

    public Composer.Box currentSuggestion() { return suggestion == null ? null : suggestion.copy(); }

    /** The UI zoomed by factor k: everything in view grows around the centre. */
    public void zoomed(float k) {
        synchronized (lock) { pendingScale *= k; }
        ignoreMotionUntil = SystemClock.uptimeMillis() + 450;
    }

    @Override
    public void analyze(@NonNull ImageProxy image) {
        try {
            if (!paused) process(image);
        } catch (Throwable t) {
            Log.e(TAG, "analyze failed", t);
        } finally {
            image.close();
        }
    }

    private void process(ImageProxy image) {
        int rot = image.getImageInfo().getRotationDegrees();
        Rect crop = image.getCropRect();
        int wantGh = Math.max(32, Math.round(GW / viewAspect));
        if (composer == null || gh != wantGh) {
            gh = wantGh;
            composer = new Composer(GW, gh);
            tracker = new Tracker(GW, gh);
            L = new float[GW * gh]; A = new float[GW * gh]; B = new float[GW * gh]; T = new float[GW * gh];
        }
        sample(image, rot, crop);

        long now = SystemClock.uptimeMillis();
        boolean isLocked;
        synchronized (lock) { isLocked = locked != null; }

        if (detector != null && now - lastDetect > (isLocked ? 600 : 280)) {
            lastDetect = now;
            detect(image, rot, crop);
        }

        // Full composition pass ~6x a second; it's cheap but the box shouldn't jitter.
        Composer.Result r = lastResult;
        if (r == null || now - lastCompose > 160) {
            lastCompose = now;
            String forced = forcedScene;
            String sceneIn = forced != null ? forced : shownScene;
            r = composer.analyze(L, A, B, dets, aspect, suggestion, sceneIn);
            if (forced == null) {
                // auto: only switch scene after it's been seen a few times in a row, so it doesn't flicker
                String guess = composer.classify(r, r.subject, dets);
                if (guess.equals(candScene)) candCount++; else { candScene = guess; candCount = 1; }
                if (candCount >= 4 && !guess.equals(shownScene)) { shownScene = guess; suggestion = null; }
            } else shownScene = forced;
            lastResult = r;
            if (r.best != null) suggestion = suggestion == null ? r.best : smooth(suggestion, r.best, 0.35f);
        }

        // Motion tracking every frame keeps a locked box glued to the scene.
        blurForTracking();
        if (resetTracker) { tracker.reset(); resetTracker = false; }
        boolean moved = tracker.update(T) && now > ignoreMotionUntil;

        State s = new State();
        synchronized (lock) {
            if (pendingScale != 1f && locked != null) {
                float k = pendingScale;
                locked = new Composer.Box(0.5f + (locked.x - 0.5f) * k, 0.5f + (locked.y - 0.5f) * k, locked.w * k, locked.h * k);
            }
            pendingScale = 1f;
            if (locked != null && moved) {
                locked.x += tracker.dx / GW;
                locked.y += tracker.dy / gh;
            }
            s.locked = locked == null ? null : locked.copy();
        }
        s.subject = r.subject;
        s.horizon = r.horizon;
        s.suggestion = suggestion == null ? null : suggestion.copy();
        s.note = r.note;
        s.clipHi = r.clipHi;
        s.meanL = r.meanL;
        s.aiReady = aiReady;
        s.scene = shownScene;
        s.sceneAuto = forcedScene == null;
        listener.onState(s);
    }

    /** Light 3x3 blur of the luma grid, used only for frame-to-frame motion matching. */
    private void blurForTracking() {
        float[] lb = T;
        int w = GW, h = gh;
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
            float sum = 0; int c = 0;
            for (int dy = -1; dy <= 1; dy++) for (int dx = -1; dx <= 1; dx++) {
                int xx = x + dx, yy = y + dy;
                if (xx < 0 || yy < 0 || xx >= w || yy >= h) continue;
                sum += L[yy * w + xx]; c++;
            }
            lb[y * w + x] = sum / c;
        }
    }

    private static Composer.Box smooth(Composer.Box a, Composer.Box b, float k) {
        return new Composer.Box(a.x + (b.x - a.x) * k, a.y + (b.y - a.y) * k, a.w + (b.w - a.w) * k, a.h + (b.h - a.h) * k);
    }

    /** Builds the upright GW x gh colour grid from the RGBA camera buffer (visible area only). */
    private void sample(ImageProxy image, int rot, Rect crop) {
        ImageProxy.PlaneProxy plane = image.getPlanes()[0];
        ByteBuffer buf = plane.getBuffer();
        int rs = plane.getRowStride(), ps = plane.getPixelStride();
        int limit = buf.limit();
        float cw = crop.width(), ch = crop.height();
        for (int gy = 0; gy < gh; gy++) {
            for (int gx = 0; gx < GW; gx++) {
                float rr = 0, gg = 0, bl = 0; int cnt = 0;
                for (int sy = 0; sy < 2; sy++) for (int sx = 0; sx < 2; sx++) {
                    float u = (gx + 0.25f + sx * 0.5f) / GW, v = (gy + 0.25f + sy * 0.5f) / gh;
                    float bu, bv;
                    switch (rot) {
                        case 90: bu = v; bv = 1 - u; break;
                        case 180: bu = 1 - u; bv = 1 - v; break;
                        case 270: bu = 1 - v; bv = u; break;
                        default: bu = u; bv = v;
                    }
                    int bx = crop.left + Math.min((int) (bu * cw), crop.width() - 1);
                    int by = crop.top + Math.min((int) (bv * ch), crop.height() - 1);
                    int idx = by * rs + bx * ps;
                    if (idx + 2 >= limit) continue;
                    rr += buf.get(idx) & 0xff; gg += buf.get(idx + 1) & 0xff; bl += buf.get(idx + 2) & 0xff; cnt++;
                }
                if (cnt == 0) cnt = 1;
                rr /= cnt; gg /= cnt; bl /= cnt;
                int i = gy * GW + gx;
                L[i] = 0.299f * rr + 0.587f * gg + 0.114f * bl;
                A[i] = rr - gg;
                B[i] = (rr + gg) / 2f - bl;
            }
        }
    }

    private void detect(ImageProxy image, int rot, Rect crop) {
        try {
            Bitmap full = image.toBitmap();
            float scale = 320f / Math.max(crop.width(), crop.height());
            Matrix m = new Matrix();
            m.postScale(scale, scale);
            m.postRotate(rot);
            Bitmap up = Bitmap.createBitmap(full, crop.left, crop.top, crop.width(), crop.height(), m, true);
            ObjectDetectorResult res = detector.detect(new BitmapImageBuilder(up).build());
            List<Composer.Det> out = new ArrayList<>();
            float W = up.getWidth(), H = up.getHeight();
            for (Detection d : res.detections()) {
                RectF b = d.boundingBox();
                List<Category> cats = d.categories();
                if (cats.isEmpty()) continue;
                Category c = cats.get(0);
                out.add(new Composer.Det(new Composer.Box(b.left / W, b.top / H, b.width() / W, b.height() / H),
                        c.categoryName(), c.score()));
            }
            dets = out;
            if (up != full) up.recycle();
            full.recycle();
        } catch (Throwable t) {
            Log.w(TAG, "detect failed", t);
        }
    }

    public void close() {
        if (detector != null) try { detector.close(); } catch (Throwable ignored) { }
    }
}
