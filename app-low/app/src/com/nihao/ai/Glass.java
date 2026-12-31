package com.nihao.ai;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Shader;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import java.util.ArrayList;
import java.util.List;
import java.util.function.DoubleConsumer;

/**
 * 液态玻璃引擎（自研实现，手法参考 design_taste 技能「进阶手法」）。
 *
 * 路线：GlassHostLayout 把非玻璃内容降采样捕获到离线 Bitmap，
 * 每块 GlassPanel 用一支 AGSL RuntimeShader 采样捕获图：
 * 超椭圆 SDF 求内缩距离/法线 → 圆柱透镜折射 → 黄金角磨砂 + haze 双层
 * → 饱和度/对比度自适应染色 → 查表式朝向高光 → 发丝线压暗。
 */
public final class Glass {
    private Glass() {}

    /** 全局玻璃强度（设置里可调，真实影响折射/磨砂）。 */
    public static float intensity = 1f;

    public static float dp(Context c, float v) {
        return v * c.getResources().getDisplayMetrics().density;
    }

    // ---------------------------------------------------------------- 弹簧
    /** 阻尼振子：所有弹出/滑动/透镜移动共用，要有过冲回弹。 */
    public static final class Spring {
        public double value, velocity, target;
        public double stiffness = 320, damping = 26; // 临界阻尼约 2*sqrt(k)=35.8，取欠阻尼出过冲

        public Spring(double initial) { value = target = initial; }

        public Spring config(double stiffness, double damping) {
            this.stiffness = stiffness; this.damping = damping; return this;
        }

        public boolean step(double dt) {
            dt = Math.min(dt, 0.05);
            double force = -stiffness * (value - target) - damping * velocity;
            velocity += force * dt;
            value += velocity * dt;
            if (Math.abs(value - target) < 0.001 && Math.abs(velocity) < 0.01) {
                value = target; velocity = 0; return true;
            }
            return false;
        }
    }

    private interface Tickable { boolean tick(double dt); }

    private static final List<Tickable> TICKERS = new ArrayList<>();
    private static boolean loopRunning = false;
    private static long lastFrameNs = 0;

    private static void ensureLoop() {
        if (loopRunning) return;
        loopRunning = true;
        lastFrameNs = 0;
        Choreographer.getInstance().postFrameCallback(new Choreographer.FrameCallback() {
            @Override public void doFrame(long frameTimeNs) {
                try {
                    double dt = lastFrameNs == 0 ? 0.016 : (frameTimeNs - lastFrameNs) / 1e9;
                    lastFrameNs = frameTimeNs;
                    for (int i = TICKERS.size() - 1; i >= 0; i--) {
                        boolean done;
                        try {
                            done = TICKERS.get(i).tick(dt);
                        } catch (Throwable e) {
                            done = true;
                        }
                        if (done && i < TICKERS.size()) TICKERS.remove(i);
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (!TICKERS.isEmpty()) {
                        Choreographer.getInstance().postFrameCallback(this);
                    } else {
                        loopRunning = false;
                    }
                }
            }
        });
    }

    /** 用弹簧驱动一个数值，onUpdate 收到当前值；返回 Spring 可改 target 打断/改向。 */
    public static Spring animate(double from, double to, double stiffness, double damping,
                                 DoubleConsumer onUpdate, Runnable onDone) {
        Spring s = new Spring(from).config(stiffness, damping);
        s.target = to;
        onUpdate.accept(from);
        TICKERS.add(dt -> {
            boolean done = s.step(dt);
            onUpdate.accept(s.value);
            if (done && onDone != null) onDone.run();
            return done;
        });
        ensureLoop();
        return s;
    }

    /** 持续 tick（如背景漂移、流光），返回的 Runnable 调用即停止。 */
    public static Runnable everyFrame(DoubleConsumer onTick) {
        final boolean[] alive = {true};
        TICKERS.add(dt -> {
            if (!alive[0]) return true;
            onTick.accept(dt);
            return false;
        });
        ensureLoop();
        return () -> alive[0] = false;
    }

    // ---------------------------------------------------------------- 宿主/捕获
    /**
     * 根布局：负责背景捕获。捕获遍里玻璃面板跳过自身绘制，
     * 其余内容以 0.35 倍降采样画进离线 Bitmap 供 shader 采样。
     * 只在 requestCapture() 后捕获（滚动/内容变化/弹窗打开时调用），
     * 避免每帧全屏捕获；面板自身动画不需要重捕获（背景没变）。
     */
    public static class GlassHostLayout extends FrameLayout {
        public static final float CAPTURE_SCALE = 0.4f;
        Bitmap captureBitmap;
        /** 上一帧捕获图：刷新时与新图交叉淡化，玻璃亮度不突变。 */
        Bitmap prevCaptureBitmap;
        long captureSwapMs = 0;
        boolean capturing = false;
        private boolean capturePending = true;
        private long lastCaptureMs = 0;

        public GlassHostLayout(Context c) { super(c); }

        public void requestCapture() { /* 低版本版不捕获背景 */ }

        @Override protected void dispatchDraw(Canvas canvas) {
            super.dispatchDraw(canvas);
        }

    }

    static GlassHostLayout findHost(View v) {
        View cur = v;
        while (cur != null) {
            if (cur instanceof GlassHostLayout) return (GlassHostLayout) cur;
            Object p = cur.getParent();
            cur = (p instanceof View) ? (View) p : null;
        }
        return null;
    }

    // 低版本版：无 AGSL，面板走半透明渐变降级（drawFallbackGlass）。

    // ---------------------------------------------------------------- 面板
    public static class GlassPanel extends FrameLayout {
        public float radiusDp = 24f;
        public int tintColor = 0x33FFFFFF;
        public float refractionDp = 72f;
        public float bevelDp = 24f;
        public float frostDp = 1.2f;
        public float haze = 0.15f;
        public float saturation = 2.0f;
        public float rim = 0.85f;
        public float dispersionDp = 0f;
        public float contrast = 0.25f;
        public float materialize = 1f;
        public float glowX, glowY, glowStrength;
        /** goo 融合：玻璃形状子矩形（px，rectW<=0 表示整块）+ 锚点圆。 */
        public float rectX, rectY, rectW = -1, rectH = -1;
        public float gooCx, gooCy, gooR, gooK;
        /** 阴影：玻璃下方的柔和投影（Canvas 画，捕获遍跳过）。 */
        public float shadowDp = 0f;

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fallbackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private android.graphics.LinearGradient fallbackGradient;
        private float fbH = -1; private int fbTop, fbBottom;
        private GlassHostLayout host;
        private final int[] loc = new int[2];
        private final int[] hostLoc = new int[2];

        public GlassPanel(Context c) {
            super(c);
            setWillNotDraw(false);
            paint.setFilterBitmap(true);
            // 不用 BlurMaskFilter：硬件加速 Canvas 上不支持，部分 OEM 直接异常/花屏。
            // 阴影改为多层半透明圆角矩形叠出柔边（见 onDraw）。
            shadowPaint.setColor(0x1E3A50);
        }

        public GlassPanel style(float radiusDp, int tint, float refraction, float frost, float haze) {
            this.radiusDp = radiusDp; this.tintColor = tint;
            this.refractionDp = refraction * 1.7f; this.frostDp = frost * 0.4f; this.haze = haze * 0.25f; // 清透折射，非毛玻璃
            invalidate();
            return this;
        }

        private static float lumaPixel(Bitmap bmp, float x, float y) {
            int ix = Math.max(0, Math.min(bmp.getWidth() - 1, Math.round(x)));
            int iy = Math.max(0, Math.min(bmp.getHeight() - 1, Math.round(y)));
            int c = bmp.getPixel(ix, iy);
            return (0.2126f * Color.red(c) + 0.7152f * Color.green(c)
                    + 0.0722f * Color.blue(c)) / 255f;
        }

        public void setMaterialize(float t) {
            materialize = t;
            invalidate();
        }

        @Override protected void dispatchDraw(Canvas canvas) {
            GlassHostLayout h = host != null ? host : (host = findHost(this));
            if (h != null && h.capturing) return; // 捕获遍：整块玻璃及其内容都不进背景
            try {
                super.dispatchDraw(canvas);
            } catch (Throwable ignored) {
                // 子内容绘制异常不带崩整帧
            }
        }

        @Override protected void onDraw(Canvas canvas) {
            try {
                drawGlass(canvas);
            } catch (Throwable e) {
                // 绘制绝不崩：任何异常都降级为渐变玻璃
                try {
                    float w = getWidth(), ht = getHeight();
                    if (w > 0 && ht > 0) {
                        float radius = Math.min(dp(getContext(), radiusDp), Math.min(w, ht) / 2f);
                        drawFallbackGlass(canvas, w, ht, radius);
                    }
                } catch (Throwable ignored) {
                }
            }
        }

        /** 降级玻璃：纵向渐变填充（上亮下透）+ 高光描边，无折射但质感接近。 */
        private void drawFallbackGlass(Canvas canvas, float w, float ht, float radius) {
            float density = getResources().getDisplayMetrics().density;
            int rawA = Color.alpha(tintColor);
            int boosted = Math.min(242, Math.max(rawA + 120, 208));
            int a = (int) (boosted * materialize);
            int top = Color.argb(Math.min(255, a + 13),
                    Color.red(tintColor), Color.green(tintColor), Color.blue(tintColor));
            int bottom = Color.argb(Math.max(0, a - 18),
                    Color.red(tintColor), Color.green(tintColor), Color.blue(tintColor));
            Paint p = fallbackPaint;
            p.setStyle(Paint.Style.FILL);
            if (fallbackGradient == null || fbH != ht || fbTop != top || fbBottom != bottom) {
                fbH = ht; fbTop = top; fbBottom = bottom;
                fallbackGradient = new android.graphics.LinearGradient(0, 0, 0, ht, top, bottom,
                        Shader.TileMode.CLAMP);
            }
            p.setShader(fallbackGradient);
            float rx = rectW > 0 ? rectX : 0f, ry = rectH > 0 ? rectY : 0f;
            float rw2 = rectW > 0 ? rectW : w, rh2 = rectH > 0 ? rectH : ht;
            canvas.drawRoundRect(rx, ry, rx + rw2, ry + rh2, radius, radius, p);
            if (gooK > 0.5f && gooR > 0) canvas.drawCircle(gooCx, gooCy, gooR, p);
            if (glowStrength > 0.01f) {
                p.setShader(new android.graphics.RadialGradient(glowX, glowY, 72f * density,
                        Color.argb((int) (70 * glowStrength * materialize), 255, 255, 255),
                        Color.TRANSPARENT, Shader.TileMode.CLAMP));
                canvas.drawRoundRect(rx, ry, rx + rw2, ry + rh2, radius, radius, p);
            }
            p.setShader(null);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(1f, density));
            p.setColor(0xB3FFFFFF);
            p.setAlpha((int) (180 * materialize));
            float rx2 = rectW > 0 ? rectX : 0f, ry2 = rectH > 0 ? rectY : 0f;
            float rw3 = rectW > 0 ? rectW : w, rh3 = rectH > 0 ? rectH : ht;
            canvas.drawRoundRect(rx2 + 0.5f, ry2 + 0.5f, rx2 + rw3 - 0.5f, ry2 + rh3 - 0.5f, radius, radius, p);
        }

        private void drawGlass(Canvas canvas) {
            GlassHostLayout h = host != null ? host : (host = findHost(this));
            if (h != null && h.capturing) return; // 捕获遍：玻璃不进背景
            float w = getWidth(), ht = getHeight();
            if (w <= 0 || ht <= 0) return;
            float density = getResources().getDisplayMetrics().density;
            float radius = Math.min(dp(getContext(), radiusDp), Math.min(w, ht) / 2f);

            if (shadowDp > 0 && materialize > 0.02f) {
                // 多层半透明叠出柔边阴影（替代 BlurMaskFilter，硬件加速安全）
                float s = dp(getContext(), Math.min(shadowDp, 2.5f)); // 阴影封顶，清透不脏
                for (int i = 3; i >= 1; i--) {
                    float grow = i * dp(getContext(), 1.4f);
                    shadowPaint.setAlpha((int) (4 * materialize));
                    canvas.drawRoundRect(2 - grow * 0.4f, s * 0.55f - grow * 0.3f,
                            w - 2 + grow * 0.4f, ht + s * 0.35f + grow * 0.5f,
                            radius + grow, radius + grow, shadowPaint);
                }
            }

            drawFallbackGlass(canvas, w, ht, radius);
        }

        /** 果冻按压：压扁横胀 + 触点辉光，松手弹簧过冲。给按钮类面板用。 */
        public void enableJellyPress() {
            setClickable(true);
            final Spring[] scaleSpring = new Spring[1];
            setOnTouchListener((v, e) -> {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN -> {
                        glowX = e.getX(); glowY = e.getY();
                        Glass.animate(0, 1, 500, 30, x -> { glowStrength = (float) x; invalidate(); }, null);
                        float cur = getScaleX();
                        scaleSpring[0] = Glass.animate(cur, 0.93, 620, 30, x -> {
                            setScaleX((float) x);
                            setScaleY(1f + (1f - (float) x) * 0.55f);
                        }, null);
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    }
                    case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        Glass.animate(glowStrength, 0, 260, 30, x -> { glowStrength = (float) x; invalidate(); }, null);
                        Glass.animate(getScaleX(), 1.0, 380, 17, x -> {
                            setScaleX((float) x);
                            setScaleY(1f + (1f - (float) x) * 0.55f);
                        }, null);
                        if (e.getActionMasked() == MotionEvent.ACTION_UP
                                && e.getX() >= 0 && e.getX() <= getWidth()
                                && e.getY() >= 0 && e.getY() <= getHeight()) {
                            performClick();
                        }
                    }
                }
                return true;
            });
        }
    }

    /** 找到祖先宿主并请求重捕获背景（滚动/内容大变后调用）。 */
    public static void requestCapture(View any) {
        GlassHostLayout h = findHost(any);
        if (h != null) h.requestCapture();
    }

    public static void addMatch(ViewGroup parent, View child) {
        parent.addView(child, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }
}
