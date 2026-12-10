package com.luka.shotfinder;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

import com.luka.shotfinder.engine.Composer;

/** Draws the grid, level, horizon, subject reticle and the yellow frame over the camera. */
public final class OverlayView extends View {

    public static final int YELLOW = 0xFFFFD60A;

    private final Paint grid = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint frame = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint frameThin = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dim = new Paint();
    private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint reticle = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint label = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint horizon = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint level = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ghost = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float dp;

    public FrameAnalyzer.State state;
    public Composer.Box drawing;      // frame being drawn with a finger (normalised)
    public boolean showGrid = true;
    public float roll = Float.NaN;    // device roll in degrees, NaN when unknown
    public float scanProgress = -1f;  // 0..1 while scanning

    public OverlayView(Context c, AttributeSet a) {
        super(c, a);
        dp = getResources().getDisplayMetrics().density;
        grid.setColor(0x55FFFFFF); grid.setStrokeWidth(1 * dp);
        frame.setColor(YELLOW); frame.setStyle(Paint.Style.STROKE); frame.setStrokeWidth(2.5f * dp);
        frameThin.setColor(0x66FFD60A); frameThin.setStrokeWidth(1 * dp);
        dim.setColor(0x80000000);
        dot.setColor(YELLOW);
        reticle.setColor(0xEEFFFFFF); reticle.setStyle(Paint.Style.STROKE); reticle.setStrokeWidth(2 * dp);
        reticle.setStrokeCap(Paint.Cap.ROUND);
        label.setColor(0xFFFFFFFF); label.setTextSize(12 * dp); label.setFakeBoldText(true);
        label.setShadowLayer(3 * dp, 0, 0, 0xAA000000);
        horizon.setColor(0x99FFFFFF); horizon.setStrokeWidth(1.5f * dp);
        horizon.setPathEffect(new DashPathEffect(new float[]{8 * dp, 6 * dp}, 0));
        level.setStrokeWidth(2.5f * dp); level.setStrokeCap(Paint.Cap.ROUND);
        ghost.setColor(0x99FFD60A); ghost.setStyle(Paint.Style.STROKE); ghost.setStrokeWidth(1.5f * dp);
        ghost.setPathEffect(new DashPathEffect(new float[]{6 * dp, 6 * dp}, 0));
    }

    @Override
    protected void onDraw(Canvas c) {
        float W = getWidth(), H = getHeight();
        FrameAnalyzer.State s = state;

        if (showGrid) {
            for (int i = 1; i <= 2; i++) {
                c.drawLine(W * i / 3f, 0, W * i / 3f, H, grid);
                c.drawLine(0, H * i / 3f, W, H * i / 3f, grid);
            }
        }

        if (s != null && s.horizon != null && s.horizon.found) {
            float y = s.horizon.y * H;
            float slope = (float) Math.tan(Math.toRadians(s.horizon.angleDeg));
            c.drawLine(0, y - slope * W / 2, W, y + slope * W / 2, horizon);
        }

        if (!Float.isNaN(roll)) drawLevel(c, W, H);

        if (s != null && s.subject != null) {
            RectF r = px(s.subject.box, W, H);
            float k = Math.min(18 * dp, Math.min(r.width(), r.height()) / 3);
            Path p = new Path();
            p.moveTo(r.left, r.top + k); p.lineTo(r.left, r.top); p.lineTo(r.left + k, r.top);
            p.moveTo(r.right - k, r.top); p.lineTo(r.right, r.top); p.lineTo(r.right, r.top + k);
            p.moveTo(r.right, r.bottom - k); p.lineTo(r.right, r.bottom); p.lineTo(r.right - k, r.bottom);
            p.moveTo(r.left + k, r.bottom); p.lineTo(r.left, r.bottom); p.lineTo(r.left, r.bottom - k);
            c.drawPath(p, reticle);
            String t = s.subject.detected ? s.subject.label : (s.subject.label.equals("the light") ? "light" : "subject");
            c.drawText(t, r.left, Math.max(14 * dp, r.top - 6 * dp), label);
        }

        Composer.Box box = drawing != null ? drawing : (s != null ? s.locked : null);
        if (box != null) {
            drawFrame(c, px(box, W, H), W, H, drawing == null);
        } else if (s != null && s.suggestion != null && scanProgress >= 0) {
            RectF r = px(s.suggestion, W, H);
            c.drawRoundRect(r, 6 * dp, 6 * dp, ghost);
            float y = scanProgress * H;
            frameThin.setStrokeWidth(2 * dp);
            c.drawLine(0, y, W, y, frameThin);
            frameThin.setStrokeWidth(1 * dp);
        }
    }

    private void drawFrame(Canvas c, RectF r, float W, float H, boolean lockedFrame) {
        Path outside = new Path();
        outside.setFillType(Path.FillType.EVEN_ODD);
        outside.addRect(0, 0, W, H, Path.Direction.CW);
        outside.addRoundRect(r, 6 * dp, 6 * dp, Path.Direction.CW);
        c.drawPath(outside, dim);
        for (int i = 1; i <= 2; i++) {
            float x = r.left + r.width() * i / 3f, y = r.top + r.height() * i / 3f;
            c.drawLine(x, r.top, x, r.bottom, frameThin);
            c.drawLine(r.left, y, r.right, y, frameThin);
        }
        c.drawRoundRect(r, 6 * dp, 6 * dp, frame);
        c.drawCircle(r.right, r.bottom, 6 * dp, dot);
        if (lockedFrame) {
            // where the frame's centre is, relative to the screen centre
            float cx = W / 2, cy = H / 2;
            c.drawCircle(cx, cy, 4 * dp, frameThin);
            float tx = Math.max(12 * dp, Math.min(W - 12 * dp, r.centerX()));
            float ty = Math.max(12 * dp, Math.min(H - 12 * dp, r.centerY()));
            if (Math.hypot(tx - cx, ty - cy) > 24 * dp) {
                c.drawLine(cx, cy, tx, ty, frameThin);
                c.drawCircle(tx, ty, 5 * dp, dot);
            }
        }
    }

    private void drawLevel(Canvas c, float W, float H) {
        float cx = W / 2, cy = H / 2, half = 48 * dp;
        boolean ok = Math.abs(roll) < 1.2f;
        level.setColor(ok ? YELLOW : 0xCCFFFFFF);
        // the real horizon appears rotated by -roll on screen
        double a = Math.toRadians(-roll);
        float dx = (float) (Math.cos(a) * half), dy = (float) (Math.sin(a) * half);
        c.drawLine(cx - half - 22 * dp, cy, cx - half - 8 * dp, cy, level);
        c.drawLine(cx + half + 8 * dp, cy, cx + half + 22 * dp, cy, level);
        c.drawLine(cx - dx, cy - dy, cx + dx, cy + dy, level);
    }

    private static RectF px(Composer.Box b, float W, float H) {
        return new RectF(b.x * W, b.y * H, (b.x + b.w) * W, (b.y + b.h) * H);
    }
}
