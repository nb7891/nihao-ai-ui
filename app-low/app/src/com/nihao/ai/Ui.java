package com.nihao.ai;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/** UI 基础件：配色、尺寸、自绘图标、背景。浅色高级感，避开紫色渐变模板味。 */
public final class Ui {
    private Ui() {}

    public static final int INK = 0xFF1A1D21;
    public static final int INK2 = 0xFF5A6068;
    public static final int INK3 = 0xFF9AA0A8;
    public static final int ACCENT = 0xFF0A84FF;
    public static final int ACCENT_DARK = 0xFF0066D6;
    public static final int BG = 0xFFF4F1EA;
    public static final int GLASS_TINT = 0x57FFFFFF;
    public static final int GLASS_TINT_SOFT = 0x45FFFFFF;
    public static final int GLASS_TINT_BLUE = 0x990A84FF;
    public static final int DANGER = 0xFFFF3B30;

    public static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    public static TextView text(Context c, String s, float sp, int color, boolean bold) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setTypeface(Typeface.create("sans", bold ? Typeface.BOLD : Typeface.NORMAL));
        t.setIncludeFontPadding(false);
        return t;
    }

    public static LinearLayout column(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    public static LinearLayout row(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    public static View spacer(Context c, int wDp, int hDp) {
        View v = new View(c);
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(c, wDp), dp(c, hDp)));
        return v;
    }

    public static FrameLayout.LayoutParams frame(int w, int h, int gravity) {
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(w, h);
        p.gravity = gravity;
        return p;
    }

    public static LinearLayout.LayoutParams lin(int w, int h) {
        return new LinearLayout.LayoutParams(w, h);
    }

    public static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    public static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;

    // ---------------------------------------------------------------- 背景
    /** 象牙白底 + 柔和彩色光斑缓慢漂移 + 极细网格，给玻璃折射提供素材。 */
    public static class BackgroundView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private LinearGradient cachedGradient;
        private int cachedW, cachedH;
        private long startMs = SystemClock.uptimeMillis();
        private Runnable stopTicker;

        public BackgroundView(Context c) { super(c); }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            startMs = SystemClock.uptimeMillis();
            final long[] last = {0};
            stopTicker = Glass.everyFrame(dt -> {
                long now = SystemClock.uptimeMillis();
                if (now - last[0] > 125) { // 约 8fps：光斑漂移极慢，省电省帧
                    last[0] = now;
                    invalidate();
                }
            });
        }

        @Override protected void onDetachedFromWindow() {
            if (stopTicker != null) stopTicker.run();
            super.onDetachedFromWindow();
        }

        @Override protected void onDraw(Canvas canvas) {
            try {
                drawBackground(canvas);
            } catch (Throwable e) {
                try { canvas.drawColor(BG); } catch (Throwable ignored) {}
            }
        }

        private void drawBackground(Canvas canvas) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float t = (SystemClock.uptimeMillis() - startMs) / 1000f;
            if (cachedGradient == null || cachedW != w || cachedH != h) {
                cachedW = w; cachedH = h;
                cachedGradient = new LinearGradient(0, 0, w, h,
                        new int[]{0xFFF7F3EC, 0xFFEFF3EE, 0xFFEAF1F6},
                        new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP);
            }
            paint.setShader(cachedGradient);
            canvas.drawRect(0, 0, w, h, paint);
            paint.setShader(null);

            // 光斑（缓慢漂移）
            blob(canvas, w * (0.16f + 0.05f * (float) Math.sin(t * 0.11)),
                    h * (0.14f + 0.04f * (float) Math.cos(t * 0.09)),
                    w * 0.52f, 0xFFFF9E4F);
            blob(canvas, w * (0.88f + 0.04f * (float) Math.cos(t * 0.08)),
                    h * (0.30f + 0.05f * (float) Math.sin(t * 0.10)),
                    w * 0.48f, 0xFF2FD3A6);
            blob(canvas, w * (0.72f + 0.05f * (float) Math.sin(t * 0.07 + 2)),
                    h * (0.86f + 0.03f * (float) Math.cos(t * 0.12)),
                    w * 0.58f, 0xFF4FA3F7);
            blob(canvas, w * (0.10f + 0.03f * (float) Math.cos(t * 0.10 + 4)),
                    h * (0.78f + 0.04f * (float) Math.sin(t * 0.08)),
                    w * 0.40f, 0xFFF2739B);

            // 极细网格
            paint.setColor(0x2E3A4A5A);
            paint.setStrokeWidth(1f);
            float step = dp(getContext(), 48);
            for (float x = step; x < w; x += step) canvas.drawLine(x, 0, x, h, paint);
            for (float y = step; y < h; y += step) canvas.drawLine(0, y, w, y, paint);
        }

        private void blob(Canvas canvas, float cx, float cy, float r, int color) {
            int center = Color.argb(215, Color.red(color), Color.green(color), Color.blue(color));
            int edge = Color.argb(0, Color.red(color), Color.green(color), Color.blue(color));
            paint.setShader(new RadialGradient(cx, cy, r, center, edge, Shader.TileMode.CLAMP));
            canvas.drawCircle(cx, cy, r, paint);
            paint.setShader(null);
        }
    }

    // ---------------------------------------------------------------- 图标
    /** 自绘描边图标（圆头线条），name 见 draw 分支。 */
    public static class IconView extends View {
        public String name;
        public int color = INK;
        public float strokeDp = 1.9f;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        public IconView(Context c, String name) {
            super(c);
            this.name = name;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
        }

        public IconView color(int c) { color = c; invalidate(); return this; }

        @Override protected void onDraw(Canvas canvas) {
            if (name == null) return;
            try {
                drawIcon(canvas);
            } catch (Throwable ignored) {
            }
        }

        private void drawIcon(Canvas canvas) {
            float w = getWidth(), h = getHeight();
            float s = Math.min(w, h);
            float cx = w / 2f, cy = h / 2f;
            float u = s / 24f; // 24 单位网格
            paint.setColor(color);
            paint.setStrokeWidth(dp(getContext(), strokeDp));
            Path p = new Path();
            switch (name) {
                case "menu2" -> { // 两条杠（用户指定）
                    line(canvas, cx - 7.5f * u, cy - 3.2f * u, cx + 7.5f * u, cy - 3.2f * u);
                    line(canvas, cx - 7.5f * u, cy + 3.2f * u, cx + 3.5f * u, cy + 3.2f * u);
                }
                case "dots" -> {
                    paint.setStyle(Paint.Style.FILL);
                    for (int i = -1; i <= 1; i++)
                        canvas.drawCircle(cx + i * 6.2f * u, cy, 1.9f * u, paint);
                    paint.setStyle(Paint.Style.STROKE);
                }
                case "plus" -> {
                    line(canvas, cx, cy - 7 * u, cx, cy + 7 * u);
                    line(canvas, cx - 7 * u, cy, cx + 7 * u, cy);
                }
                case "arrowUp" -> {
                    line(canvas, cx, cy + 8 * u, cx, cy - 7.5f * u);
                    p.moveTo(cx - 5.5f * u, cy - 2.5f * u);
                    p.lineTo(cx, cy - 8 * u);
                    p.lineTo(cx + 5.5f * u, cy - 2.5f * u);
                    canvas.drawPath(p, paint);
                }
                case "stop" -> {
                    paint.setStyle(Paint.Style.FILL);
                    float r = 5.2f * u;
                    canvas.drawRoundRect(cx - r, cy - r, cx + r, cy + r, 2.4f * u, 2.4f * u, paint);
                    paint.setStyle(Paint.Style.STROKE);
                }
                case "brain" -> { // 深度思考：星芒+圆
                    sparkle(canvas, cx - 2.5f * u, cy - 2.5f * u, 7.5f * u);
                    sparkle(canvas, cx + 6f * u, cy + 5.5f * u, 4.2f * u);
                }
                case "gauge" -> { // 速度：仪表
                    RectF arc = new RectF(cx - 8.5f * u, cy - 6.5f * u, cx + 8.5f * u, cy + 10.5f * u);
                    canvas.drawArc(arc, 180, 180, false, paint);
                    line(canvas, cx, cy + 2 * u, cx + 5.2f * u, cy - 3.4f * u);
                    paint.setStyle(Paint.Style.FILL);
                    canvas.drawCircle(cx, cy + 2 * u, 1.7f * u, paint);
                    paint.setStyle(Paint.Style.STROKE);
                }
                case "search" -> {
                    canvas.drawCircle(cx - 2.5f * u, cy - 2.5f * u, 6.5f * u, paint);
                    line(canvas, cx + 2.3f * u, cy + 2.3f * u, cx + 8f * u, cy + 8f * u);
                }
                case "gear" -> {
                    canvas.drawCircle(cx, cy, 3.4f * u, paint);
                    for (int i = 0; i < 8; i++) {
                        double a = Math.PI / 4 * i;
                        line(canvas,
                                cx + (float) Math.cos(a) * 6.2f * u, cy + (float) Math.sin(a) * 6.2f * u,
                                cx + (float) Math.cos(a) * 8.6f * u, cy + (float) Math.sin(a) * 8.6f * u);
                    }
                }
                case "bug" -> {
                    canvas.drawRoundRect(cx - 5.5f * u, cy - 4f * u, cx + 5.5f * u, cy + 8f * u,
                            5.5f * u, 5.5f * u, paint);
                    line(canvas, cx, cy - 4 * u, cx, cy + 8 * u);
                    line(canvas, cx - 5.5f * u, cy - 1 * u, cx - 9.5f * u, cy - 4.5f * u);
                    line(canvas, cx + 5.5f * u, cy - 1 * u, cx + 9.5f * u, cy - 4.5f * u);
                    line(canvas, cx - 5.5f * u, cy + 5 * u, cx - 9.5f * u, cy + 8.5f * u);
                    line(canvas, cx + 5.5f * u, cy + 5 * u, cx + 9.5f * u, cy + 8.5f * u);
                    p.moveTo(cx - 3 * u, cy - 6.5f * u);
                    p.quadTo(cx - 5.5f * u, cy - 10 * u, cx - 8 * u, cy - 9.5f * u);
                    p.moveTo(cx + 3 * u, cy - 6.5f * u);
                    p.quadTo(cx + 5.5f * u, cy - 10 * u, cx + 8 * u, cy - 9.5f * u);
                    canvas.drawPath(p, paint);
                }
                case "chatPlus" -> {
                    p.moveTo(cx - 8.5f * u, cy - 7.5f * u);
                    p.lineTo(cx + 8.5f * u, cy - 7.5f * u);
                    p.quadTo(cx + 10.5f * u, cy - 7.5f * u, cx + 10.5f * u, cy - 5.5f * u);
                    p.lineTo(cx + 10.5f * u, cy + 4.5f * u);
                    p.quadTo(cx + 10.5f * u, cy + 6.5f * u, cx + 8.5f * u, cy + 6.5f * u);
                    p.lineTo(cx - 3.5f * u, cy + 6.5f * u);
                    p.lineTo(cx - 8.5f * u, cy + 10.5f * u);
                    p.lineTo(cx - 8.5f * u, cy - 5.5f * u);
                    p.quadTo(cx - 8.5f * u, cy - 7.5f * u, cx - 8.5f * u, cy - 7.5f * u);
                    canvas.drawPath(p, paint);
                    line(canvas, cx, cy - 4 * u, cx, cy + 3.5f * u);
                    line(canvas, cx - 3.75f * u, cy - 0.25f * u, cx + 3.75f * u, cy - 0.25f * u);
                }
                case "megaphone" -> {
                    p.moveTo(cx - 9 * u, cy - 2.5f * u);
                    p.lineTo(cx + 7.5f * u, cy - 8.5f * u);
                    p.lineTo(cx + 7.5f * u, cy + 7.5f * u);
                    p.lineTo(cx - 9 * u, cy + 2.5f * u);
                    p.close();
                    canvas.drawPath(p, paint);
                    line(canvas, cx - 5.5f * u, cy + 3.2f * u, cx - 4f * u, cy + 9.5f * u);
                    p.reset();
                    p.moveTo(cx + 10.5f * u, cy - 3.5f * u);
                    p.quadTo(cx + 12.5f * u, cy, cx + 10.5f * u, cy + 3.5f * u);
                    canvas.drawPath(p, paint);
                }
                case "chevronDown" -> {
                    p.moveTo(cx - 6.5f * u, cy - 2.5f * u);
                    p.lineTo(cx, cy + 4f * u);
                    p.lineTo(cx + 6.5f * u, cy - 2.5f * u);
                    canvas.drawPath(p, paint);
                }
                case "chevronLeft" -> {
                    p.moveTo(cx + 2.5f * u, cy - 6.5f * u);
                    p.lineTo(cx - 4f * u, cy);
                    p.lineTo(cx + 2.5f * u, cy + 6.5f * u);
                    canvas.drawPath(p, paint);
                }
                case "chevronRight" -> {
                    p.moveTo(cx - 2.5f * u, cy - 6.5f * u);
                    p.lineTo(cx + 4f * u, cy);
                    p.lineTo(cx - 2.5f * u, cy + 6.5f * u);
                    canvas.drawPath(p, paint);
                }
                case "check" -> {
                    p.moveTo(cx - 8f * u, cy + 0.5f * u);
                    p.lineTo(cx - 2.5f * u, cy + 6f * u);
                    p.lineTo(cx + 8.5f * u, cy - 6.5f * u);
                    canvas.drawPath(p, paint);
                }
                case "close" -> {
                    line(canvas, cx - 6.5f * u, cy - 6.5f * u, cx + 6.5f * u, cy + 6.5f * u);
                    line(canvas, cx + 6.5f * u, cy - 6.5f * u, cx - 6.5f * u, cy + 6.5f * u);
                }
                case "trash" -> {
                    line(canvas, cx - 8.5f * u, cy - 6.5f * u, cx + 8.5f * u, cy - 6.5f * u);
                    p.moveTo(cx - 6.5f * u, cy - 6.5f * u);
                    p.lineTo(cx - 5f * u, cy + 9f * u);
                    p.lineTo(cx + 5f * u, cy + 9f * u);
                    p.lineTo(cx + 6.5f * u, cy - 6.5f * u);
                    canvas.drawPath(p, paint);
                    line(canvas, cx - 3.5f * u, cy - 6.5f * u, cx - 3.5f * u, cy - 10f * u);
                    line(canvas, cx + 3.5f * u, cy - 6.5f * u, cx + 3.5f * u, cy - 10f * u);
                    line(canvas, cx - 3.5f * u, cy - 10f * u, cx + 3.5f * u, cy - 10f * u);
                }
                case "image" -> {
                    canvas.drawRoundRect(cx - 9.5f * u, cy - 8f * u, cx + 9.5f * u, cy + 8f * u,
                            2.5f * u, 2.5f * u, paint);
                    canvas.drawCircle(cx - 4.5f * u, cy - 3.5f * u, 2f * u, paint);
                    p.moveTo(cx - 9.5f * u, cy + 5.5f * u);
                    p.lineTo(cx - 2.5f * u, cy - 1f * u);
                    p.lineTo(cx + 2.5f * u, cy + 3.5f * u);
                    p.lineTo(cx + 5.5f * u, cy + 0.5f * u);
                    p.lineTo(cx + 9.5f * u, cy + 5.5f * u);
                    canvas.drawPath(p, paint);
                }
                case "file" -> {
                    p.moveTo(cx - 6.5f * u, cy - 10f * u);
                    p.lineTo(cx + 2.5f * u, cy - 10f * u);
                    p.lineTo(cx + 7.5f * u, cy - 5f * u);
                    p.lineTo(cx + 7.5f * u, cy + 10f * u);
                    p.lineTo(cx - 6.5f * u, cy + 10f * u);
                    p.close();
                    canvas.drawPath(p, paint);
                    p.reset();
                    p.moveTo(cx + 2.5f * u, cy - 10f * u);
                    p.lineTo(cx + 2.5f * u, cy - 5f * u);
                    p.lineTo(cx + 7.5f * u, cy - 5f * u);
                    canvas.drawPath(p, paint);
                }
                case "globe" -> {
                    canvas.drawCircle(cx, cy, 9f * u, paint);
                    canvas.drawOval(new RectF(cx - 4.2f * u, cy - 9f * u, cx + 4.2f * u, cy + 9f * u), paint);
                    line(canvas, cx - 9f * u, cy, cx + 9f * u, cy);
                }
                case "download" -> {
                    line(canvas, cx, cy - 9.5f * u, cx, cy + 4.5f * u);
                    p.moveTo(cx - 5.5f * u, cy - 1f * u);
                    p.lineTo(cx, cy + 5f * u);
                    p.lineTo(cx + 5.5f * u, cy - 1f * u);
                    canvas.drawPath(p, paint);
                    p.reset();
                    p.moveTo(cx - 9f * u, cy + 7f * u);
                    p.lineTo(cx - 9f * u, cy + 10f * u);
                    p.lineTo(cx + 9f * u, cy + 10f * u);
                    p.lineTo(cx + 9f * u, cy + 7f * u);
                    canvas.drawPath(p, paint);
                }
                case "copy" -> {
                    canvas.drawRoundRect(cx - 3.5f * u, cy - 3.5f * u, cx + 9.5f * u, cy + 10f * u,
                            2.5f * u, 2.5f * u, paint);
                    p.moveTo(cx - 9.5f * u, cy + 3.5f * u);
                    p.lineTo(cx - 9.5f * u, cy - 7.5f * u);
                    p.quadTo(cx - 9.5f * u, cy - 10f * u, cx - 7f * u, cy - 10f * u);
                    p.lineTo(cx + 3.5f * u, cy - 10f * u);
                    canvas.drawPath(p, paint);
                }
                case "logout" -> {
                    p.moveTo(cx + 2f * u, cy - 8.5f * u);
                    p.lineTo(cx - 7f * u, cy - 8.5f * u);
                    p.lineTo(cx - 7f * u, cy + 8.5f * u);
                    p.lineTo(cx + 2f * u, cy + 8.5f * u);
                    canvas.drawPath(p, paint);
                    line(canvas, cx - 1f * u, cy, cx + 9.5f * u, cy);
                    p.reset();
                    p.moveTo(cx + 5f * u, cy - 4.5f * u);
                    p.lineTo(cx + 9.5f * u, cy);
                    p.lineTo(cx + 5f * u, cy + 4.5f * u);
                    canvas.drawPath(p, paint);
                }
                case "sparkle" -> sparkle(canvas, cx, cy, 9.5f * u);
                case "drop" -> {
                    p.moveTo(cx, cy - 10.5f * u);
                    p.cubicTo(cx + 6.5f * u, cy - 2f * u, cx + 8.5f * u, cy + 2.5f * u,
                            cx + 8.5f * u, cy + 5f * u);
                    p.cubicTo(cx + 8.5f * u, cy + 9.5f * u, cx + 4.5f * u, cy + 11f * u,
                            cx, cy + 11f * u);
                    p.cubicTo(cx - 4.5f * u, cy + 11f * u, cx - 8.5f * u, cy + 9.5f * u,
                            cx - 8.5f * u, cy + 5f * u);
                    p.cubicTo(cx - 8.5f * u, cy + 2.5f * u, cx - 6.5f * u, cy - 2f * u,
                            cx, cy - 10.5f * u);
                    canvas.drawPath(p, paint);
                }
                default -> canvas.drawCircle(cx, cy, 6f * u, paint);
            }
        }

        private void line(Canvas canvas, float x1, float y1, float x2, float y2) {
            canvas.drawLine(x1, y1, x2, y2, paint);
        }

        private void sparkle(Canvas canvas, float cx, float cy, float r) {
            Path p = new Path();
            p.moveTo(cx, cy - r);
            p.quadTo(cx + r * 0.16f, cy - r * 0.16f, cx + r, cy);
            p.quadTo(cx + r * 0.16f, cy + r * 0.16f, cx, cy + r);
            p.quadTo(cx - r * 0.16f, cy + r * 0.16f, cx - r, cy);
            p.quadTo(cx - r * 0.16f, cy - r * 0.16f, cx, cy - r);
            canvas.drawPath(p, paint);
        }
    }
}
