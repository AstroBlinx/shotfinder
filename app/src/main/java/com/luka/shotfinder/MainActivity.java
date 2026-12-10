package com.luka.shotfinder;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.hardware.Sensor;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureRequest;
import android.util.Range;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Size;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.ComponentActivity;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.camera.camera2.interop.Camera2CameraControl;
import androidx.camera.camera2.interop.Camera2CameraInfo;
import androidx.camera.camera2.interop.CaptureRequestOptions;
import androidx.camera.camera2.interop.ExperimentalCamera2Interop;
import androidx.camera.core.Camera;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.FocusMeteringAction;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageCapture;
import androidx.camera.core.ImageCaptureException;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.MeteringPoint;
import androidx.camera.core.Preview;
import androidx.camera.core.UseCaseGroup;
import androidx.camera.core.ViewPort;
import androidx.camera.core.ZoomState;
import androidx.camera.extensions.ExtensionMode;
import androidx.camera.extensions.ExtensionsManager;
import androidx.camera.core.resolutionselector.AspectRatioStrategy;
import androidx.camera.core.resolutionselector.ResolutionSelector;
import androidx.camera.core.resolutionselector.ResolutionStrategy;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;

import com.google.common.util.concurrent.ListenableFuture;
import com.luka.shotfinder.engine.Composer;
import com.luka.shotfinder.engine.Editor;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public class MainActivity extends ComponentActivity implements FrameAnalyzer.Listener, SensorEventListener {

    private enum Mode { LIVE, SCANNING, LOCKED }

    private static final String[] ASPECT_NAMES = {"3:4", "4:5", "1:1", "9:16"};
    private static final float[] ASPECTS = {3f / 4f, 4f / 5f, 1f, 9f / 16f};
    private static final long SCAN_MS = 1300;

    private PreviewView preview;
    private OverlayView overlay;
    private TextView guide, note, hint, scan, gridBtn, sceneBtn, autoBtn, proBtn, proLabel, modes, adjLabel, message, reviewNote;
    private LinearLayout aspects, zooms, looks, frames, adjusts;
    private SeekBar adjBar, proBar;
    private LinearLayout proPanel, proChips;

    // camera sessions: the normal one (with live AI) and the phone's Night mode, swapped in at the shutter
    private ProcessCameraProvider provider;
    private Preview previewUC;
    private ImageAnalysis analysisUC;
    private ViewPort viewPort;
    private ExtensionsManager extensions;
    private boolean nightAvail, hdrAvail, extChecked;

    // pro mode
    private boolean proSupported, proOn;
    private long[] shutters; private int[] isos;
    private int shutterIdx, isoIdx, proParam;   // proParam 0 = shutter, 1 = ISO
    private ImageView thumb, reviewImage;
    private View review, flash, shutter;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService analysisExec = Executors.newSingleThreadExecutor();
    private final ExecutorService workExec = Executors.newSingleThreadExecutor();
    private FrameAnalyzer analyzer;
    private Camera camera;
    private ImageCapture capture;
    private SensorManager sensors;

    private Mode mode = Mode.LIVE;
    private int aspectIdx = 0;
    private float zoom = 1f, minZoom = 1f, maxZoom = 1f;
    private FrameAnalyzer.State latest;
    private long lastGuide, scanStart;
    private boolean wasAligned;
    private float roll = Float.NaN;
    private String lockNote = "";
    private float dp;

    // auto shoot
    private boolean autoShoot = true, autoZoomed, capturing;
    private long alignedSince, autoScanAt, lockedAt;
    private float gyro = 1f;            // smoothed rotation speed, rad/s
    private int sceneIdx = 0;           // index into Composer.SCENES, 0 = auto

    private Bitmap shot, shotSmall;
    private Editor.Params edit, autoEdit;
    private String shotScene = Composer.EVERYDAY;
    private int adjIdx = 0;
    private boolean rendering, renderAgain;
    private int lookIdx = 1, frameIdx = 0;
    private Uri lastUri;
    private int renderToken;

    private final ActivityResultLauncher<String> askCamera =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
                if (granted) startCamera();
                else showMessage("Shotfinder needs the camera to coach your shots.\n\nAllow camera access in Settings › Apps › Shotfinder › Permissions.");
            });

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_main);
        dp = getResources().getDisplayMetrics().density;

        preview = findViewById(R.id.preview);
        overlay = findViewById(R.id.overlay);
        guide = findViewById(R.id.guide);
        note = findViewById(R.id.note);
        hint = findViewById(R.id.hint);
        scan = findViewById(R.id.scan);
        gridBtn = findViewById(R.id.gridBtn);
        sceneBtn = findViewById(R.id.sceneBtn);
        autoBtn = findViewById(R.id.autoBtn);
        proBtn = findViewById(R.id.proBtn);
        proLabel = findViewById(R.id.proLabel);
        proBar = findViewById(R.id.proBar);
        proPanel = findViewById(R.id.proPanel);
        proChips = findViewById(R.id.proChips);
        modes = findViewById(R.id.modes);
        adjusts = findViewById(R.id.adjusts);
        adjBar = findViewById(R.id.adjBar);
        adjLabel = findViewById(R.id.adjLabel);
        message = findViewById(R.id.message);
        aspects = findViewById(R.id.aspects);
        zooms = findViewById(R.id.zooms);
        thumb = findViewById(R.id.thumb);
        review = findViewById(R.id.review);
        reviewImage = findViewById(R.id.reviewImage);
        reviewNote = findViewById(R.id.reviewNote);
        looks = findViewById(R.id.looks);
        frames = findViewById(R.id.frames);
        flash = findViewById(R.id.flash);
        shutter = findViewById(R.id.shutter);

        preview.setScaleType(PreviewView.ScaleType.FILL_CENTER);
        preview.setImplementationMode(PreviewView.ImplementationMode.COMPATIBLE);

        View top = findViewById(R.id.topBar), bottom = findViewById(R.id.bottomBar), reviewButtons = findViewById(R.id.reviewButtons);
        final int topPad = top.getPaddingTop(), bottomPad = bottom.getPaddingBottom(), rbPad = reviewButtons.getPaddingBottom();
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root), (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            top.setPadding(top.getPaddingLeft(), topPad + bars.top, top.getPaddingRight(), top.getPaddingBottom());
            bottom.setPadding(bottom.getPaddingLeft(), bottom.getPaddingTop(), bottom.getPaddingRight(), bottomPad + bars.bottom);
            review.setPadding(0, bars.top, 0, 0);
            reviewButtons.setPadding(reviewButtons.getPaddingLeft(), reviewButtons.getPaddingTop(), reviewButtons.getPaddingRight(), rbPad + bars.bottom);
            return insets;
        });

        styleControls();
        buildAspectChips();
        buildReviewChips();

        analyzer = new FrameAnalyzer(this, this);
        analyzer.setAspect(ASPECTS[aspectIdx]);
        sensors = (SensorManager) getSystemService(SENSOR_SERVICE);

        scan.setOnClickListener(v -> { if (mode == Mode.LOCKED) clearFrame(); else startScan(); });
        gridBtn.setOnClickListener(v -> {
            overlay.showGrid = !overlay.showGrid;
            gridBtn.setAlpha(overlay.showGrid ? 1f : 0.5f);
            overlay.invalidate();
        });
        guide.setOnClickListener(v -> { if (guide.getTag() == Boolean.TRUE) zoomToFrame(); });
        sceneBtn.setOnClickListener(v -> {
            sceneIdx = (sceneIdx + 1) % Composer.SCENES.length;
            analyzer.setScene(Composer.SCENES[sceneIdx]);
            if (mode == Mode.LOCKED) clearFrame();
            if (latest != null) updateSceneChip(latest);
        });
        autoBtn.setOnClickListener(v -> {
            autoShoot = !autoShoot;
            styleAuto();
            autoScanAt = SystemClock.uptimeMillis() + 800;
            Toast.makeText(this, autoShoot ? "Auto shoot on: it frames and takes the photo for you." : "Auto shoot off", Toast.LENGTH_SHORT).show();
        });
        proBtn.setOnClickListener(v -> setPro(!proOn));
        proBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar b, int progress, boolean fromUser) {
                if (!fromUser) return;
                if (proParam == 0) shutterIdx = progress; else isoIdx = progress;
                applyPro();
            }
            @Override public void onStartTrackingTouch(SeekBar b) { }
            @Override public void onStopTrackingTouch(SeekBar b) { }
        });
        adjBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar b, int progress, boolean fromUser) {
                if (!fromUser || edit == null) return;
                setAdj(adjIdx, (progress - 100) / 100f);
                showAdjLabel();
                if (lookIdx == 0) { lookIdx = 1; refreshLookChips(); }
                renderPreview();
            }
            @Override public void onStartTrackingTouch(SeekBar b) { }
            @Override public void onStopTrackingTouch(SeekBar b) { }
        });
        shutter.setOnClickListener(v -> takePhoto());
        thumb.setOnClickListener(v -> openLast());
        findViewById(R.id.retake).setOnClickListener(v -> closeReview());
        findViewById(R.id.save).setOnClickListener(v -> savePhoto());
        overlay.setOnTouchListener(this::onOverlayTouch);

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera();
        else askCamera.launch(Manifest.permission.CAMERA);
    }

    // ---------------- camera ----------------

    private void startCamera() {
        message.setVisibility(View.GONE);
        preview.post(() -> {
            ListenableFuture<ProcessCameraProvider> f = ProcessCameraProvider.getInstance(this);
            f.addListener(() -> {
                try { bind(f.get()); }
                catch (Exception e) { showMessage("Couldn't open the camera.\n\n" + e.getMessage()); }
            }, ContextCompat.getMainExecutor(this));
        });
    }

    private void bind(ProcessCameraProvider provider) {
        this.provider = provider;
        previewUC = new Preview.Builder().build();
        previewUC.setSurfaceProvider(preview.getSurfaceProvider());

        analysisUC = new ImageAnalysis.Builder()
                .setResolutionSelector(new ResolutionSelector.Builder()
                        .setResolutionStrategy(new ResolutionStrategy(new Size(640, 480),
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                        .build())
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build();
        analysisUC.setAnalyzer(analysisExec, analyzer);

        capture = new ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                .setResolutionSelector(new ResolutionSelector.Builder()
                        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                        .setResolutionStrategy(new ResolutionStrategy(new Size(4032, 3024),
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                        .build())
                .build();

        viewPort = preview.getViewPort();
        bindNormal();
        analyzer.setViewAspect(preview.getWidth() / (float) Math.max(1, preview.getHeight()));

        ZoomState zs = camera.getCameraInfo().getZoomState().getValue();
        if (zs != null) { minZoom = zs.getMinZoomRatio(); maxZoom = zs.getMaxZoomRatio(); zoom = zs.getZoomRatio(); }
        buildZoomChips();
        setupPro();
        checkExtensions();
        setGuide("Tap Scan for the best shot", false);
    }

    /** The everyday session: preview + live AI + full-quality capture. */
    private void bindNormal() {
        UseCaseGroup.Builder group = new UseCaseGroup.Builder().addUseCase(previewUC).addUseCase(analysisUC).addUseCase(capture);
        if (viewPort != null) group.setViewPort(viewPort);
        provider.unbindAll();
        camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, group.build());
        if (Math.abs(zoom - 1f) > 0.01f) camera.getCameraControl().setZoomRatio(zoom);
        if (proOn) applyPro();
    }

    /** Asks the phone which of its own camera modes other apps may use, and shows the answer. */
    private void checkExtensions() {
        if (extChecked) return;
        extChecked = true;
        ListenableFuture<ExtensionsManager> f = ExtensionsManager.getInstanceAsync(this, provider);
        f.addListener(() -> {
            try {
                extensions = f.get();
                nightAvail = extensions.isExtensionAvailable(CameraSelector.DEFAULT_BACK_CAMERA, ExtensionMode.NIGHT);
                hdrAvail = extensions.isExtensionAvailable(CameraSelector.DEFAULT_BACK_CAMERA, ExtensionMode.HDR);
                boolean auto = extensions.isExtensionAvailable(CameraSelector.DEFAULT_BACK_CAMERA, ExtensionMode.AUTO);
                modes.setText("Phone modes: Night " + (nightAvail ? "✓" : "✗") + " · HDR " + (hdrAvail ? "✓" : "✗")
                        + " · Auto " + (auto ? "✓" : "✗") + (proSupported ? " · Pro ✓" : ""));
            } catch (Exception e) {
                modes.setText("Phone modes: not available on this phone" + (proSupported ? " · Pro ✓" : ""));
            }
        }, ContextCompat.getMainExecutor(this));
    }

    private void setZoom(float z) {
        if (camera == null) return;
        z = Math.max(minZoom, Math.min(maxZoom, z));
        float k = z / zoom;
        if (Math.abs(k - 1f) < 0.01f) return;
        camera.getCameraControl().setZoomRatio(z);
        analyzer.zoomed(k);
        zoom = z;
        highlightZoom();
    }

    private void meterAt(float nx, float ny) {
        if (camera == null) return;
        MeteringPoint pt = preview.getMeteringPointFactory().createPoint(nx * preview.getWidth(), ny * preview.getHeight());
        int flags = proOn ? FocusMeteringAction.FLAG_AF : (FocusMeteringAction.FLAG_AF | FocusMeteringAction.FLAG_AE);
        FocusMeteringAction a = new FocusMeteringAction.Builder(pt, flags)
                .setAutoCancelDuration(4, TimeUnit.SECONDS).build();
        camera.getCameraControl().startFocusAndMetering(a);
    }

    // ---------------- live guidance ----------------

    @Override
    public void onState(FrameAnalyzer.State s) {
        main.post(() -> {
            latest = s;
            overlay.state = s;
            if (mode == Mode.SCANNING) {
                float t = (SystemClock.uptimeMillis() - scanStart) / (float) SCAN_MS;
                overlay.scanProgress = Math.min(1f, t);
                if (t >= 1f) finishScan();
            }
            overlay.invalidate();
            long now = SystemClock.uptimeMillis();
            if (now - lastGuide > 150) { lastGuide = now; updateGuide(s); }
        });
    }

    private void updateSceneChip(FrameAnalyzer.State s) {
        sceneBtn.setText(s.sceneAuto ? "✦ " + s.scene : s.scene + " ·  tap to change");
    }

    private void updateGuide(FrameAnalyzer.State s) {
        updateSceneChip(s);
        long now = SystemClock.uptimeMillis();
        if (mode == Mode.SCANNING) { setGuide("Finding the shot…", false); return; }
        if (review.getVisibility() == View.VISIBLE || capturing) return;
        boolean levelOff = !Float.isNaN(roll) && Math.abs(roll) > 2f;
        String tip = s.clipHi > 0.08f ? "Tip: tap the bright area so it doesn't blow out." :
                s.meanL < 40 ? "Tip: it's dark, so brace your arms and hold still." : "";

        if (mode == Mode.LIVE || s.locked == null) {
            if (levelOff) setGuide(roll > 0 ? "↺  Rotate left to level" : "↻  Rotate right to level", false);
            else setGuide("Tap Scan for the best shot", false);
            note.setText(join(join(s.note, Composer.tip(s.scene)), tip));
            hint.setText(autoShoot ? "Auto shoot is on: point at your subject and hold steady." :
                    s.aiReady ? "Tap Scan, or drag on the screen to draw your own frame." :
                    "Loading the AI… you can already Scan or draw a frame.");
            wasAligned = false;
            if (autoShoot && camera != null && now > autoScanAt && !levelOff) { autoScanAt = now + 2500; startScan(); }
            return;
        }
        if (autoShoot && now - lockedAt > 15000) {   // never lined up: look again
            clearFrame();
            autoScanAt = now + 300;
            return;
        }

        Composer.Box b = s.locked;
        float dx = b.cx() - 0.5f, dy = b.cy() - 0.5f;
        float vw = preview.getWidth(), vh = preview.getHeight();
        boolean offX = Math.abs(dx) > 0.06f, offY = Math.abs(dy) * vh > 0.06f * vw;
        note.setText(join(lockNote, tip));
        if (offX || offY) {
            String h = offX ? (dx > 0 ? "right" : "left") : "";
            String v = offY ? (dy > 0 ? "down" : "up") : "";
            String arrow = offX && offY ? (dy < 0 ? (dx > 0 ? "↗" : "↖") : (dx > 0 ? "↘" : "↙"))
                    : offX ? (dx > 0 ? "→" : "←") : (dy > 0 ? "↓" : "↑");
            String words = !h.isEmpty() && !v.isEmpty() ? v + " and " + h : h + v;
            setGuide(arrow + "  Aim " + words, false);
            hint.setText("Move the phone until the dot reaches the centre.");
            wasAligned = false; alignedSince = 0;
        } else if (levelOff) {
            setGuide(roll > 0 ? "↺  Rotate left to level" : "↻  Rotate right to level", false);
            hint.setText("Almost there. Straighten the horizon.");
            wasAligned = false; alignedSince = 0;
        } else {
            float fill = Math.min(1f / b.w, 1f / b.h);
            boolean canZoom = fill > 1.25f && zoom * 1.1f < maxZoom;
            if (autoShoot) {
                if (canZoom && !autoZoomed) {
                    autoZoomed = true; alignedSince = 0;
                    zoomToFrame();
                    setGuide("Zooming in…", false);
                    return;
                }
                boolean steady = gyro < 0.07f;
                if (!steady) { alignedSince = 0; setGuide("Hold still…", false); hint.setText("Auto shoot fires when you're steady."); }
                else {
                    if (alignedSince == 0) alignedSince = now;
                    long left = 700 - (now - alignedSince);
                    if (left <= 0) { alignedSince = 0; takePhoto(); return; }
                    setGuide("Hold it… ", false);
                    hint.setText("Taking the photo for you.");
                }
                guide.setBackground(pill(OverlayView.YELLOW));
                guide.setTextColor(0xFF000000);
                if (!wasAligned) overlay.performHapticFeedback(HapticFeedbackConstants.CONFIRM);
                wasAligned = true;
                return;
            }
            if (canZoom) {
                setGuide(String.format(java.util.Locale.US, "Centred · tap to zoom %.1f×", zoom * fill * 0.96f), true);
                hint.setText("Or just shoot: the photo is cropped to the frame.");
            } else {
                setGuide("Perfect · take the shot", false);
                hint.setText("Hold still and tap the shutter.");
            }
            if (!wasAligned) overlay.performHapticFeedback(HapticFeedbackConstants.CONFIRM);
            wasAligned = true;
            guide.setBackground(pill(OverlayView.YELLOW));
            guide.setTextColor(0xFF000000);
        }
    }

    private void setGuide(String text, boolean tappable) {
        guide.setText(text);
        guide.setTag(tappable);
        guide.setBackground(pill(tappable ? OverlayView.YELLOW : 0xCC111111));
        guide.setTextColor(tappable ? 0xFF000000 : 0xFFFFFFFF);
    }

    private static String join(String a, String b) {
        if (a == null || a.isEmpty()) return b == null ? "" : b;
        if (b == null || b.isEmpty()) return a;
        return a + "\n" + b;
    }

    // ---------------- scan / draw / lock ----------------

    private void startScan() {
        if (camera == null) return;
        mode = Mode.SCANNING;
        scanStart = SystemClock.uptimeMillis();
        overlay.scanProgress = 0f;
        setGuide("Finding the shot…", false);
    }

    private void finishScan() {
        overlay.scanProgress = -1f;
        Composer.Box b = analyzer.currentSuggestion();
        if (b == null) {
            mode = Mode.LIVE;
            if (!autoShoot) Toast.makeText(this, "Couldn't find a shot. Point at something and try again.", Toast.LENGTH_SHORT).show();
            return;
        }
        lockNote = latest != null ? latest.note : "";
        lockFrame(b);
    }

    private void lockFrame(Composer.Box b) {
        analyzer.lock(b);
        mode = Mode.LOCKED;
        lockedAt = SystemClock.uptimeMillis();
        autoZoomed = false; alignedSince = 0;
        overlay.drawing = null;
        scan.setText("Clear");
        scan.setBackground(pill(0xFFFFFFFF));
        meterAt(Math.max(0, Math.min(1, b.cx())), Math.max(0, Math.min(1, b.cy())));
        overlay.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
    }

    private void clearFrame() {
        analyzer.lock(null);
        mode = Mode.LIVE;
        lockNote = "";
        scan.setText("Scan");
        scan.setBackground(pill(OverlayView.YELLOW));
        overlay.invalidate();
    }

    private void zoomToFrame() {
        FrameAnalyzer.State s = latest;
        if (s == null || s.locked == null) return;
        float fill = Math.min(1f / s.locked.w, 1f / s.locked.h) * 0.96f;
        setZoom(zoom * fill);
    }

    private float downX, downY;
    private boolean dragging;

    @SuppressLint("ClickableViewAccessibility")
    private boolean onOverlayTouch(View v, MotionEvent e) {
        float W = v.getWidth(), H = v.getHeight();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = e.getX(); downY = e.getY(); dragging = false;
                return true;
            case MotionEvent.ACTION_MOVE: {
                float dx = e.getX() - downX, dy = e.getY() - downY;
                if (!dragging && Math.hypot(dx, dy) < 14 * dp) return true;
                if (!dragging) {
                    dragging = true;
                    if (mode == Mode.SCANNING) { mode = Mode.LIVE; overlay.scanProgress = -1f; }
                    hint.setText("Size the frame. It locks when you let go.");
                }
                float a = ASPECTS[aspectIdx];
                float w = Math.max(Math.abs(dx), Math.abs(dy) * a), h = w / a;
                float left = dx < 0 ? downX - w : downX, topY = dy < 0 ? downY - h : downY;
                overlay.drawing = new Composer.Box(left / W, topY / H, w / W, h / H);
                overlay.invalidate();
                return true;
            }
            case MotionEvent.ACTION_UP:
                if (dragging && overlay.drawing != null) {
                    Composer.Box b = overlay.drawing;
                    if (b.w * W > 60 * dp) { lockNote = "Your frame. Line it up and shoot."; lockFrame(b); }
                    else { overlay.drawing = null; overlay.invalidate(); }
                } else {
                    meterAt(e.getX() / W, e.getY() / H);
                }
                dragging = false;
                return true;
            case MotionEvent.ACTION_CANCEL:
                overlay.drawing = null; dragging = false; overlay.invalidate();
                return true;
        }
        return false;
    }

    // ---------------- level ----------------

    @Override
    protected void onResume() {
        super.onResume();
        Sensor g = sensors.getDefaultSensor(Sensor.TYPE_GRAVITY);
        if (g == null) g = sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        if (g != null) sensors.registerListener(this, g, SensorManager.SENSOR_DELAY_UI);
        Sensor gy = sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        if (gy != null) sensors.registerListener(this, gy, SensorManager.SENSOR_DELAY_UI);
        else gyro = 0f;   // no gyroscope: don't block auto shoot on steadiness
    }

    @Override
    protected void onPause() {
        super.onPause();
        sensors.unregisterListener(this);
    }

    @Override
    public void onSensorChanged(SensorEvent e) {
        if (e.sensor.getType() == Sensor.TYPE_GYROSCOPE) {
            float w = (float) Math.sqrt(e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2]);
            gyro += (w - gyro) * 0.3f;
            return;
        }
        float ax = e.values[0], ay = e.values[1], az = e.values[2];
        if (Math.abs(az) > 8.5f || ay < 3f) { roll = Float.NaN; overlay.roll = Float.NaN; return; }  // flat or upside down
        float r = (float) Math.toDegrees(Math.atan2(-ax, ay));
        roll = Float.isNaN(roll) ? r : roll + (r - roll) * 0.25f;
        overlay.roll = roll;
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) { }

    // ---------------- capture ----------------

    private void takePhoto() {
        if (capture == null || capturing) return;
        capturing = true;
        final float rollAtShot = roll;
        final String sceneAtShot = latest != null ? latest.scene : Composer.EVERYDAY;
        final FrameAnalyzer.State s = latest;
        final Composer.Box box = s != null && mode == Mode.LOCKED && s.locked != null ? s.locked.copy() : null;
        final float aspect = ASPECTS[aspectIdx];
        final String n = box != null ? lockNote : (s != null ? s.note : "");
        shutter.animate().scaleX(0.88f).scaleY(0.88f).setDuration(80).withEndAction(() ->
                shutter.animate().scaleX(1f).scaleY(1f).setDuration(120).start()).start();

        if (Composer.NIGHT.equals(sceneAtShot) && nightAvail && !proOn && extensions != null) {
            try { nightCapture(box, aspect, n, sceneAtShot, rollAtShot); return; }
            catch (Throwable t) { rebindNormalSafe(); }   // fall through to a normal photo
        }
        flash.setAlpha(0.7f);
        flash.animate().alpha(0f).setDuration(250).start();
        capture.takePicture(workExec, captured(box, aspect, n, sceneAtShot, rollAtShot, false));
    }

    /** Swaps to the phone's own Night mode just for this shot, then swaps back. */
    private void nightCapture(Composer.Box box, float aspect, String n, String scene, float roll) {
        analyzer.setPaused(true);
        setGuide("Night mode: hold still… a few seconds", false);
        hint.setText("Your phone is stacking several frames into one.");
        CameraSelector nightSel = extensions.getExtensionEnabledCameraSelector(CameraSelector.DEFAULT_BACK_CAMERA, ExtensionMode.NIGHT);
        Preview p = new Preview.Builder().build();
        p.setSurfaceProvider(preview.getSurfaceProvider());
        ImageCapture ic = new ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY).build();
        UseCaseGroup.Builder g = new UseCaseGroup.Builder().addUseCase(p).addUseCase(ic);
        if (viewPort != null) g.setViewPort(viewPort);
        provider.unbindAll();
        Camera c = provider.bindToLifecycle(this, nightSel, g.build());
        try { if (Math.abs(zoom - 1f) > 0.01f) c.getCameraControl().setZoomRatio(zoom); } catch (Throwable ignored) { }
        ic.takePicture(workExec, captured(box, aspect, n, scene, roll, true));
    }

    private void rebindNormalSafe() {
        try { bindNormal(); }
        catch (Throwable t) { showMessage("Couldn't restart the camera.\n\n" + t.getMessage()); }
        analyzer.setPaused(review.getVisibility() == View.VISIBLE);
    }

    private ImageCapture.OnImageCapturedCallback captured(Composer.Box box, float aspect, String n, String scene,
                                                          float rollAtShot, boolean night) {
        return new ImageCapture.OnImageCapturedCallback() {
            @Override
            public void onCaptureSuccess(@NonNull ImageProxy image) {
                Bitmap full;
                try { full = decode(image); } catch (Throwable t) { full = null; } finally { image.close(); }
                if (night) main.post(MainActivity.this::rebindNormalSafe);
                if (full == null) { main.post(() -> capturing = false); toast("Couldn't read the photo."); return; }
                Bitmap cropped = cropTo(full, box, aspect);
                Editor.Params auto = PhotoFinisher.autoParams(cropped, scene, rollAtShot);
                if (night) {   // already processed by the phone: go gentle
                    auto.exposure = Math.min(auto.exposure, 0f);
                    auto.sharpen = 0.08f; auto.clarity = 0.05f;
                    auto.shadows = Math.min(auto.shadows, 0.1f);
                }
                String note2 = night ? join("Shot with your phone's Night mode.", n) : n;
                main.post(() -> { capturing = false; openReview(cropped, note2, scene, auto); });
            }

            @Override
            public void onError(@NonNull ImageCaptureException e) {
                main.post(() -> {
                    capturing = false;
                    if (night) rebindNormalSafe();
                });
                toast("Photo failed: " + e.getMessage());
            }
        };
    }

    // ---------------- pro mode ----------------

    private static final long[] SHUTTERS_NS = {
            250_000L, 500_000L, 1_000_000L, 2_000_000L, 4_000_000L, 8_000_000L, 16_666_667L,
            33_333_333L, 66_666_667L, 125_000_000L, 250_000_000L, 500_000_000L, 1_000_000_000L};
    private static final int[] ISOS = {50, 100, 200, 400, 800, 1600, 3200, 6400};

    @androidx.annotation.OptIn(markerClass = ExperimentalCamera2Interop.class)
    private void setupPro() {
        try {
            Camera2CameraInfo info = Camera2CameraInfo.from(camera.getCameraInfo());
            int[] caps = info.getCameraCharacteristic(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
            boolean manual = false;
            if (caps != null) for (int c : caps) if (c == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) manual = true;
            Range<Long> exp = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
            Range<Integer> iso = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
            if (!manual || exp == null || iso == null) return;
            List<Long> sh = new ArrayList<>();
            for (long v : SHUTTERS_NS) if (v >= exp.getLower() && v <= exp.getUpper()) sh.add(v);
            List<Integer> is = new ArrayList<>();
            for (int v : ISOS) if (v >= iso.getLower() && v <= iso.getUpper()) is.add(v);
            if (sh.size() < 3 || is.size() < 3) return;
            shutters = new long[sh.size()]; for (int i = 0; i < shutters.length; i++) shutters[i] = sh.get(i);
            isos = new int[is.size()]; for (int i = 0; i < isos.length; i++) isos[i] = is.get(i);
            shutterIdx = indexNear(shutters, 16_666_667L);
            isoIdx = indexNear(isos, 200);
            proSupported = true;
            proBtn.setVisibility(View.VISIBLE);
            proBtn.setBackground(pill(0x55000000));
            proChips.removeAllViews();
            String[] names = {"Shutter", "ISO", "Night preset", "Auto"};
            for (int i = 0; i < names.length; i++) {
                final int idx = i;
                TextView t = chip(names[i], i == 0);
                t.setOnClickListener(v -> proChip(idx));
                proChips.addView(t);
            }
        } catch (Throwable t) {
            proSupported = false;
        }
    }

    private void proChip(int idx) {
        if (idx == 3) { setPro(false); return; }
        if (idx == 2) {   // a sensible starting point for night handheld
            shutterIdx = indexNear(shutters, 125_000_000L);
            isoIdx = indexNear(isos, 800);
            applyPro();
            idx = 0;
        }
        proParam = idx;
        for (int j = 0; j < proChips.getChildCount(); j++) setChip((TextView) proChips.getChildAt(j), j == idx);
        proBar.setMax((proParam == 0 ? shutters.length : isos.length) - 1);
        proBar.setProgress(proParam == 0 ? shutterIdx : isoIdx);
        showProLabel();
    }

    private void setPro(boolean on) {
        if (!proSupported || camera == null) return;
        proOn = on;
        proPanel.setVisibility(on ? View.VISIBLE : View.GONE);
        proBtn.setBackground(pill(on ? OverlayView.YELLOW : 0x55000000));
        proBtn.setTextColor(on ? 0xFF000000 : 0xFFFFFFFF);
        if (on) { proChip(0); applyPro(); }
        else clearPro();
    }

    @androidx.annotation.OptIn(markerClass = ExperimentalCamera2Interop.class)
    private void applyPro() {
        if (!proOn || camera == null || shutters == null) return;
        long ns = shutters[shutterIdx];
        try {
            Camera2CameraControl.from(camera.getCameraControl()).setCaptureRequestOptions(new CaptureRequestOptions.Builder()
                    .setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    .setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, ns)
                    .setCaptureRequestOption(CaptureRequest.SENSOR_FRAME_DURATION, Math.max(ns, 33_333_333L))
                    .setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, isos[isoIdx])
                    .build());
        } catch (Throwable t) { toast("Pro settings not accepted: " + t.getMessage()); }
        showProLabel();
    }

    @androidx.annotation.OptIn(markerClass = ExperimentalCamera2Interop.class)
    private void clearPro() {
        try { Camera2CameraControl.from(camera.getCameraControl()).clearCaptureRequestOptions(); } catch (Throwable ignored) { }
    }

    private void showProLabel() {
        if (shutters == null) return;
        long ns = shutters[shutterIdx];
        String sh = ns >= 1_000_000_000L ? "1 s" : "1/" + Math.round(1e9 / ns) + " s";
        proLabel.setText(proParam == 0 ? sh : "ISO " + isos[isoIdx]);
        if (ns >= 66_666_667L) hint.setText("Slow shutter: rest the phone on something solid. Night mode is off in Pro.");
        else if (isos[isoIdx] >= 1600) hint.setText("High ISO is brighter but grainier.");
        else hint.setText("Pro: " + sh + " · ISO " + isos[isoIdx]);
    }

    private static int indexNear(long[] a, long v) { int b = 0; for (int i = 0; i < a.length; i++) if (Math.abs(a[i] - v) < Math.abs(a[b] - v)) b = i; return b; }
    private static int indexNear(int[] a, int v) { int b = 0; for (int i = 0; i < a.length; i++) if (Math.abs(a[i] - v) < Math.abs(a[b] - v)) b = i; return b; }

    private static Bitmap decode(ImageProxy image) {
        ByteBuffer buf = image.getPlanes()[0].getBuffer();
        buf.rewind();
        byte[] bytes = new byte[buf.remaining()];
        buf.get(bytes);
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
        int sample = 1;
        while (Math.max(o.outWidth, o.outHeight) / sample > 4600) sample *= 2;
        o = new BitmapFactory.Options();
        o.inSampleSize = sample;
        Bitmap b = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
        if (b == null) return null;
        Rect c = image.getCropRect();
        int l = clampI(c.left / sample, 0, b.getWidth() - 1), t = clampI(c.top / sample, 0, b.getHeight() - 1);
        int w = clampI(c.width() / sample, 1, b.getWidth() - l), h = clampI(c.height() / sample, 1, b.getHeight() - t);
        Matrix m = new Matrix();
        m.postRotate(image.getImageInfo().getRotationDegrees());
        Bitmap out = Bitmap.createBitmap(b, l, t, w, h, m, true);
        if (out != b) b.recycle();
        return out;
    }

    /** Crops to the locked frame, or centre-crops to the chosen aspect. */
    private static Bitmap cropTo(Bitmap b, Composer.Box box, float aspect) {
        int W = b.getWidth(), H = b.getHeight();
        int l, t, w, h;
        if (box != null) {
            float x0 = Math.max(0, box.x), y0 = Math.max(0, box.y);
            float x1 = Math.min(1, box.x + box.w), y1 = Math.min(1, box.y + box.h);
            l = Math.round(x0 * W); t = Math.round(y0 * H); w = Math.round((x1 - x0) * W); h = Math.round((y1 - y0) * H);
        } else {
            if (W / (float) H > aspect) { h = H; w = Math.round(H * aspect); } else { w = W; h = Math.round(W / aspect); }
            l = (W - w) / 2; t = (H - h) / 2;
        }
        w = clampI(w, 16, W - l); h = clampI(h, 16, H - t);
        if (l == 0 && t == 0 && w == W && h == H) return b;
        Bitmap out = Bitmap.createBitmap(b, l, t, w, h);
        if (out != b) b.recycle();
        return out;
    }

    // ---------------- review ----------------

    private void openReview(Bitmap b, String n, String scene, Editor.Params auto) {
        shot = b;   // old bitmaps are left to the garbage collector: a save or render may still be using them
        float k = 1200f / Math.max(b.getWidth(), b.getHeight());
        shotSmall = k < 1 ? Bitmap.createScaledBitmap(b, Math.round(b.getWidth() * k), Math.round(b.getHeight() * k), true) : b.copy(Bitmap.Config.ARGB_8888, false);
        shotScene = scene;
        autoEdit = auto;
        edit = auto.copy();
        lookIdx = 1;
        refreshLookChips();
        selectAdj(adjIdx);
        analyzer.setPaused(true);
        review.setVisibility(View.VISIBLE);
        String head = scene + " · pro edit applied" + (Math.abs(auto.straighten) > 0.05f ? ", horizon straightened" : "");
        reviewNote.setText(n == null || n.isEmpty() ? head : head + "\n" + n);
        renderPreview();
    }

    private void closeReview() {
        review.setVisibility(View.GONE);
        analyzer.setPaused(false);
        reviewImage.setImageDrawable(null);
        if (autoShoot) { clearFrame(); autoScanAt = SystemClock.uptimeMillis() + 1200; }
    }

    /** Renders the small preview; if settings change mid-render it renders once more at the end. */
    private void renderPreview() {
        if (shotSmall == null) return;
        if (rendering) { renderAgain = true; return; }
        rendering = true; renderAgain = false;
        final Bitmap src = shotSmall;
        final Editor.Params p = edit == null ? null : edit.copy();
        final int look = lookIdx, frame = frameIdx;
        workExec.execute(() -> {
            Bitmap out = PhotoFinisher.finish(src, p, look, frame);
            main.post(() -> {
                rendering = false;
                if (review.getVisibility() == View.VISIBLE) reviewImage.setImageBitmap(out);
                if (renderAgain) renderPreview();
            });
        });
    }

    // ---- adjustments: one slider, chips choose what it controls ----

    private static final String[] ADJ = {"Light", "Contrast", "Highlights", "Shadows", "Warmth", "Colour", "Clarity", "Straighten", "Reset"};

    private float getAdj(int i) {
        switch (i) {
            case 0: return edit.exposure / 2f;
            case 1: return edit.contrast;
            case 2: return edit.highlights;
            case 3: return edit.shadows;
            case 4: return edit.warmth;
            case 5: return edit.saturation;
            case 6: return edit.clarity;
            case 7: return edit.straighten / 10f;
            default: return 0;
        }
    }

    private void setAdj(int i, float v) {
        switch (i) {
            case 0: edit.exposure = v * 2f; break;
            case 1: edit.contrast = v; break;
            case 2: edit.highlights = v; break;
            case 3: edit.shadows = v; break;
            case 4: edit.warmth = v; break;
            case 5: edit.saturation = v; break;
            case 6: edit.clarity = v; break;
            case 7: edit.straighten = v * 10f; break;
        }
    }

    private void selectAdj(int i) {
        if (i == ADJ.length - 1) {   // Reset back to the auto edit
            if (autoEdit != null) edit = autoEdit.copy();
            renderPreview();
            i = adjIdx;
        }
        adjIdx = i;
        for (int j = 0; j < adjusts.getChildCount(); j++) setChip((TextView) adjusts.getChildAt(j), j == adjIdx);
        if (edit != null) adjBar.setProgress(Math.round(100 + getAdj(adjIdx) * 100));
        showAdjLabel();
    }

    private void showAdjLabel() {
        if (edit == null) return;
        float v = getAdj(adjIdx);
        String val = adjIdx == 7 ? String.format(java.util.Locale.US, "%+.1f°", edit.straighten)
                : String.format(java.util.Locale.US, "%+d", Math.round(v * 100));
        adjLabel.setText(ADJ[adjIdx] + "  " + val);
    }

    private void refreshLookChips() {
        for (int j = 0; j < looks.getChildCount(); j++) setChip((TextView) looks.getChildAt(j), j == lookIdx);
    }

    private void savePhoto() {
        final Bitmap src = shot;
        if (src == null) return;
        final int look = lookIdx, frame = frameIdx;
        final Editor.Params p = edit == null ? null : edit.copy();
        Toast.makeText(this, "Saving…", Toast.LENGTH_SHORT).show();
        workExec.execute(() -> {
            try {
                Bitmap out = PhotoFinisher.finish(src, p, look, frame);
                Uri uri = PhotoFinisher.save(getContentResolver(), out);
                Bitmap t = Bitmap.createScaledBitmap(out, 160, Math.max(1, Math.round(160f * out.getHeight() / out.getWidth())), true);
                out.recycle();
                main.post(() -> {
                    lastUri = uri;
                    thumb.setImageBitmap(t);
                    Toast.makeText(this, "Saved to Photos › Shotfinder", Toast.LENGTH_SHORT).show();
                    closeReview();
                });
            } catch (Throwable e) {
                toast("Couldn't save: " + e.getMessage());
            }
        });
    }

    private void openLast() {
        if (lastUri == null) return;
        try {
            Intent i = new Intent(Intent.ACTION_VIEW).setDataAndType(lastUri, "image/jpeg")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(i);
        } catch (Exception e) { toast("No gallery app found."); }
    }

    @Override
    public void onBackPressed() {
        if (review.getVisibility() == View.VISIBLE) { closeReview(); return; }
        if (mode == Mode.LOCKED) { clearFrame(); return; }
        super.onBackPressed();
    }

    // ---------------- chips & styling ----------------

    private void styleControls() {
        scan.setBackground(pill(OverlayView.YELLOW));
        gridBtn.setBackground(pill(0x55000000));
        sceneBtn.setBackground(pill(0x55000000));
        styleAuto();
        GradientDrawable ring = new GradientDrawable();
        ring.setShape(GradientDrawable.OVAL);
        ring.setStroke(Math.round(4 * dp), 0xFFFFFFFF);
        shutter.setBackground(ring);
        GradientDrawable inner = new GradientDrawable();
        inner.setShape(GradientDrawable.OVAL);
        inner.setColor(0xFFFFFFFF);
        findViewById(R.id.shutterInner).setBackground(inner);
        GradientDrawable th = new GradientDrawable();
        th.setCornerRadius(10 * dp);
        th.setColor(0xFF222222);
        th.setStroke(Math.round(1.5f * dp), 0x88FFFFFF);
        thumb.setBackground(th);
        thumb.setClipToOutline(true);
        findViewById(R.id.retake).setBackground(pill(0xFF262626));
        findViewById(R.id.save).setBackground(pill(OverlayView.YELLOW));
    }

    private void styleAuto() {
        autoBtn.setBackground(pill(autoShoot ? OverlayView.YELLOW : 0x55000000));
        autoBtn.setTextColor(autoShoot ? 0xFF000000 : 0xFFFFFFFF);
        autoBtn.setText(autoShoot ? "Auto shoot ON" : "Auto shoot");
    }

    private GradientDrawable pill(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setCornerRadius(100 * dp);
        d.setColor(color);
        return d;
    }

    private TextView chip(String text, boolean on) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(13);
        t.setPadding(Math.round(14 * dp), 0, Math.round(14 * dp), 0);
        t.setGravity(android.view.Gravity.CENTER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, Math.round(40 * dp));
        lp.setMarginEnd(Math.round(6 * dp));
        t.setLayoutParams(lp);
        setChip(t, on);
        return t;
    }

    private void setChip(TextView t, boolean on) {
        t.setBackground(pill(on ? OverlayView.YELLOW : 0x55000000));
        t.setTextColor(on ? 0xFF000000 : 0xFFFFFFFF);
        t.setTypeface(null, on ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
    }

    private void buildAspectChips() {
        aspects.removeAllViews();
        for (int i = 0; i < ASPECTS.length; i++) {
            final int idx = i;
            TextView t = chip(ASPECT_NAMES[i], i == aspectIdx);
            t.setOnClickListener(v -> {
                aspectIdx = idx;
                for (int j = 0; j < aspects.getChildCount(); j++) setChip((TextView) aspects.getChildAt(j), j == idx);
                analyzer.setAspect(ASPECTS[idx]);
                if (mode == Mode.LOCKED) clearFrame();
            });
            aspects.addView(t);
        }
    }

    private final List<Float> zoomSteps = new ArrayList<>();

    private void buildZoomChips() {
        zooms.removeAllViews();
        zoomSteps.clear();
        for (float z : new float[]{0.5f, 1f, 2f, 3f, 5f}) {
            if (z < minZoom - 0.05f || z > maxZoom + 0.05f) continue;
            zoomSteps.add(z);
        }
        if (zoomSteps.size() < 2) return;
        for (float z : zoomSteps) {
            String label = z < 1 ? ".5×" : ((int) z) + "×";
            TextView t = chip(label, false);
            t.setOnClickListener(v -> setZoom(z));
            zooms.addView(t);
        }
        highlightZoom();
    }

    private void highlightZoom() {
        int best = -1; float bestD = Float.MAX_VALUE;
        for (int i = 0; i < zoomSteps.size(); i++) {
            float d = Math.abs(zoomSteps.get(i) - zoom);
            if (d < bestD) { bestD = d; best = i; }
        }
        for (int i = 0; i < zooms.getChildCount(); i++) {
            TextView t = (TextView) zooms.getChildAt(i);
            boolean on = i == best && bestD < 0.15f;
            setChip(t, on);
            if (i == best && !on) t.setText(String.format(java.util.Locale.US, "%.1f×", zoom));
            else t.setText(zoomSteps.get(i) < 1 ? ".5×" : ((int) (float) zoomSteps.get(i)) + "×");
        }
    }

    private void buildReviewChips() {
        for (int i = 0; i < PhotoFinisher.LOOKS.length; i++) {
            final int idx = i;
            TextView t = chip(PhotoFinisher.LOOKS[i], i == lookIdx);
            t.setOnClickListener(v -> {
                lookIdx = idx;
                refreshLookChips();
                renderPreview();
            });
            looks.addView(t);
        }
        for (int i = 0; i < ADJ.length; i++) {
            final int idx = i;
            TextView t = chip(ADJ[i], i == adjIdx);
            t.setOnClickListener(v -> selectAdj(idx));
            adjusts.addView(t);
        }
        for (int i = 0; i < PhotoFinisher.FRAMES.length; i++) {
            final int idx = i;
            TextView t = chip(PhotoFinisher.FRAMES[i], i == frameIdx);
            t.setOnClickListener(v -> {
                frameIdx = idx;
                for (int j = 0; j < frames.getChildCount(); j++) setChip((TextView) frames.getChildAt(j), j == idx);
                renderPreview();
            });
            frames.addView(t);
        }
    }

    // ---------------- misc ----------------

    private void showMessage(String m) {
        message.setText(m);
        message.setVisibility(View.VISIBLE);
    }

    private void toast(String m) { main.post(() -> Toast.makeText(this, m, Toast.LENGTH_LONG).show()); }

    private static int clampI(int v, int a, int b) { return v < a ? a : Math.min(v, b); }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        analysisExec.shutdown();
        workExec.shutdown();
        analyzer.close();
    }
}
