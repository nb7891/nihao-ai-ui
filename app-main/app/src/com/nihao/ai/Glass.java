package com.nihao.ai;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RuntimeShader;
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
        public static final float CAPTURE_SCALE = 0.35f;
        Bitmap captureBitmap;
        /** 上一帧捕获图：刷新时与新图交叉淡化，玻璃亮度不突变。 */
        Bitmap prevCaptureBitmap;
        long captureSwapMs = 0;
        boolean capturing = false;
        private boolean capturePending = true;
        private long lastCaptureMs = 0;

        public GlassHostLayout(Context c) { super(c); }

        public void requestCapture() {
            capturePending = true;
            invalidate();
        }

        @Override protected void dispatchDraw(Canvas canvas) {
            if (!capturing && capturePending && getWidth() > 0 && getHeight() > 0) {
                long now = SystemClock.uptimeMillis();
                if (now - lastCaptureMs >= 700 || captureBitmap == null) {
                    try {
                        doCapture();
                    } catch (Throwable e) {
                        captureBitmap = null; // 捕获失败：面板走降级绘制，不崩
                    }
                    capturePending = false;
                    lastCaptureMs = now;
                } else {
                    postDelayed(this::invalidate, 705);
                }
            }
            super.dispatchDraw(canvas);
        }

        private void doCapture() {
            int w = Math.max(1, Math.min(2048, (int) Math.ceil(getWidth() * CAPTURE_SCALE)));
            int h = Math.max(1, Math.min(2048, (int) Math.ceil(getHeight() * CAPTURE_SCALE)));
            // 双缓冲：画进另一块缓冲，旧图保留作交叉淡化的起点，不 recycle。
            Bitmap target = prevCaptureBitmap;
            if (target == null || target.isRecycled()
                    || target.getWidth() != w || target.getHeight() != h) {
                target = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            }
            Canvas c = new Canvas(target);
            c.drawColor(0xFFF4F1EA);
            c.scale(CAPTURE_SCALE, CAPTURE_SCALE);
            capturing = true;
            try {
                super.dispatchDraw(c);
            } finally {
                capturing = false;
            }
            // 关键修复：某些 OEM 上子 View（ScrollView 渐隐边/硬件层）会把捕获图
            // 局部清成透明黑，shader 采样后变成大块灰色条纹。用 DST_OVER 把
            // 透明区填回象牙底色，保证捕获图处处不透明。
            c.setMatrix(new android.graphics.Matrix());
            c.drawColor(0xFFF4F1EA, android.graphics.PorterDuff.Mode.DST_OVER);
            prevCaptureBitmap = captureBitmap;
            captureBitmap = target;
            captureSwapMs = prevCaptureBitmap != null ? SystemClock.uptimeMillis() : 0;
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

    // ---------------------------------------------------------------- Shader
    private static final String AGSL = """
        uniform float2 uSize;
        uniform float2 uOrigin;
        uniform float uCapScale;
        uniform float2 uCapSize;
        uniform float uRadius;
        uniform float uDensity;
        uniform float4 uTint;
        uniform float4 uOptics;
        uniform float4 uFx;
        uniform float4 uGlow;
        uniform float4 uRect;
        uniform float4 uGoo;
        uniform float uMix;
        uniform float uBehind;
        uniform shader uTex;
        uniform shader uTexOld;

        float luma(float3 c) { return dot(c, float3(0.2126, 0.7152, 0.0722)); }
        half4 samp(float2 p) {
            float2 cp = clamp(p, float2(1.0), max(uCapSize - 1.0, float2(1.0)));
            // 捕获刷新交叉淡化：新旧背景图之间平滑过渡，亮度不跳
            float sm = uMix * uMix * (3.0 - 2.0 * uMix);
            return mix(uTexOld.eval(cp), uTex.eval(cp), half(sm));
        }


        float sdRoundRect(float2 p) {
            float2 half_ = uRect.zw * 0.5;
            float r = min(uRadius, min(half_.x, half_.y));
            float2 q = abs(p - uRect.xy - half_) - (half_ - r);
            return length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - r;
        }

        half4 main(float2 coord) {
            float2 half_ = uRect.zw * 0.5;
            float minHalf = min(half_.x, half_.y);
            float sdf = sdRoundRect(coord);
            float eps = 1.0;
            float2 grad = float2(
                sdRoundRect(coord + float2(eps, 0.0)) - sdRoundRect(coord - float2(eps, 0.0)),
                sdRoundRect(coord + float2(0.0, eps)) - sdRoundRect(coord - float2(0.0, eps)));
            float gl = length(grad);
            float2 normal = gl > 0.0001 ? grad / gl : float2(0.0, -1.0);
            if (uGoo.w > 0.5) {
                float2 gc = coord - uGoo.xy;
                float dCircle = length(gc) - uGoo.z;
                float k = uGoo.w;
                float hh = clamp(0.5 + 0.5 * (dCircle - sdf) / k, 0.0, 1.0);
                float2 cNormal = length(gc) > 0.001 ? gc / length(gc) : float2(0.0, -1.0);
                normal = mix(cNormal, normal, hh);
                float nl = length(normal);
                if (nl > 0.001) normal = normal / nl;
                sdf = mix(dCircle, sdf, hh) - k * hh * (1.0 - hh);
            }
            float shapeAlpha = 1.0 - smoothstep(-0.9, 0.9, sdf);
            if (shapeAlpha <= 0.001) return half4(0.0);
            float inset = max(-sdf, 0.0);

            float t = clamp(uFx.x, 0.0, 1.0);
            float refraction = uOptics.x * t;
            float bevel = max(min(uOptics.y, minHalf), 0.001);
            float frost = uOptics.z * t;
            float saturation = 1.0 + (min(uOptics.w, 1.65) - 1.0) * t;
            float rim = uFx.y * t;
            float haze = uFx.z * t;
            float contrast = uFx.w;
            float dispersion = uGlow.w * t;

            float rise = clamp(1.0 - inset / bevel, 0.0, 1.0);
            float2 shift;
            if (refraction < 0.0) {
                float env = smoothstep(0.0, bevel, inset) * (1.0 - smoothstep(bevel, max(minHalf, bevel + 1.0), inset));
                shift = normal * (-refraction) * env;
            } else {
                float depth = min(refraction, minHalf) * (1.0 - sqrt(max(1.0 - rise * rise, 0.0)));
                shift = -normal * depth;
            }
            float2 hostPoint = uOrigin + coord + shift;
            float2 cap = hostPoint * uCapScale;

            float frostAmt = frost * (0.12 + 0.88 * rise * rise); // 中心清晰，边缘才轻微柔化
            float hazeRadius = frost * 2.0 + 6.0 * uDensity;
            float3 base;
            float baseA;
            if (frostAmt > 0.6 || haze > 0.01) {
                float4 sumF = float4(0.0);
                float4 sumH = float4(0.0);
                float wSum = 0.0;
                for (int i = 0; i < 12; i++) {
                    float fi = float(i);
                    float ang = fi * 2.399963;
                    float rr = sqrt((fi + 0.5) / 12.0);
                    float2 dir = float2(cos(ang), sin(ang)) * rr;
                    float w = exp(-rr * 1.1);
                    sumF += float4(samp(cap + dir * frostAmt * uCapScale)) * w;
                    sumH += float4(samp(cap + dir * hazeRadius * uCapScale)) * w;
                    wSum += w;
                }
                float4 frosted = sumF / wSum;
                float4 hazed = sumH / wSum;
                float4 mixed = mix(frosted, hazed, haze * 0.30);
                base = mixed.rgb;
                baseA = mixed.a;
            } else {
                float4 s0 = float4(samp(cap));
                base = s0.rgb;
                baseA = s0.a;
            }

            if (dispersion > 0.01 && inset < dispersion * 2.5) {
                float fall = 1.0 - inset / (dispersion * 2.5);
                float2 part = normal.yx * 0.5 * dispersion * fall * uCapScale;
                float rC = samp(cap + part).r;
                float bC = samp(cap - part).b;
                base = float3(rC, base.g, bC);
            }

            // 捕获图若仍有透明/黑区，回退象牙底色，绝不显灰块
            base = mix(float3(0.957, 0.945, 0.918), base, clamp(baseA, 0.0, 1.0));
            base = mix(float3(luma(base)), base, saturation);

            float tintLuma = luma(uTint.rgb);
            float behindLuma = uBehind; // CPU 侧时间平滑后的背后亮度，不随捕获刷新跳变
            float sign_ = tintLuma > 0.5 ? 1.0 : -1.0;
            float clash = clamp((sign_ * (tintLuma - behindLuma) - 0.28) / 0.5, 0.0, 1.0);
            // 自适应大幅减弱（0.35→0.10）：tint 亮度基本固定，杜绝时暗时亮
            float cover = clamp(0.26 * t + uTint.a * 0.82 * t + (1.0 - uTint.a * t) * clash * contrast * 0.06, 0.0, 0.96); // 乳白底+ tint：减弱通透，文字更稳、不闪
            float3 rgb = mix(base, uTint.rgb, cover);
            rgb = mix(rgb, float3(0.985, 0.98, 0.965), 0.10 * t); // 轻微乳白，不灰不透
            float alpha = shapeAlpha * clamp(0.12 + 0.88 * t, 0.0, 1.0);

            float facing = (0.30 + 0.70 * max(-normal.y, 0.0)) * mix(0.55, 1.0, abs(normal.y));
            float hair = 0.67 * uDensity;
            float band = clamp(1.0 - max(inset - hair, 0.0) / (1.0 * uDensity), 0.0, 1.0);
            float tail = clamp(1.0 - max(inset - hair, 0.0) / (4.5 * uDensity), 0.0, 1.0) * 0.35;
            float shine = clamp(rim * facing * max(band, tail), 0.0, 1.0);
            rgb += (float3(1.0) - rgb) * shine * 0.95;

            float line = clamp((hair - inset) + 0.5, 0.0, 1.0);
            if (line > 0.001) {
                float4 under = float4(samp((uOrigin + coord) * uCapScale));
                float3 dark = max(under.rgb - float3(0.298), under.rgb * 0.22);
                float amt = mix(0.08, 0.22, pow(abs(normal.x), 3.0));
                rgb = mix(rgb, mix(under.rgb, dark, amt), line * t);
            }

            if (uGlow.z > 0.001) {
                float d = distance(coord, uGlow.xy);
                float gr = 72.0 * uDensity;
                rgb += float3(1.0) * (uGlow.z * exp(-d * d / (gr * gr)) * 0.30);
            }

            rgb = clamp(rgb, float3(0.0), float3(1.0));
            return half4(half3(rgb * alpha), half(alpha));
        }
        """;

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

        /** shader 在本机不可用（编译/uniform/绑定抛异常）后全局降级，绝不反复抛。 */
        private static boolean shaderBroken = false;

        private RuntimeShader shader;
        private BitmapShader bitmapShader;
        private Bitmap boundBitmap;
        private BitmapShader oldBitmapShader;
        private Bitmap boundOldBitmap;
        /** 背后亮度平滑值（-1 未初始化），lerp 缓动避免帧间跳变。 */
        private float smoothedBehind = -1f;
        private long lastBehindMs = 0;
        private float cachedTargetBehind = -1f;
        private long lastSampleMs = 0;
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
                shaderBroken = true;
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
            int a = (int) (Color.alpha(tintColor) * materialize);
            int top = Color.argb(Math.min(255, a + 40),
                    Color.red(tintColor), Color.green(tintColor), Color.blue(tintColor));
            int bottom = Color.argb(Math.max(0, a - 30),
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

            Bitmap bmp = h != null ? h.captureBitmap : null;
            if (shaderBroken || bmp == null || bmp.isRecycled()) {
                drawFallbackGlass(canvas, w, ht, radius);
                return;
            }

            if (shader == null) shader = new RuntimeShader(AGSL);
            if (boundBitmap != bmp) {
                boundBitmap = bmp;
                bitmapShader = new BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                try {
                    shader.setInputBuffer("uTex", bitmapShader);
                } catch (Throwable e) {
                    shader.setInputShader("uTex", bitmapShader);
                }
            }
            Bitmap oldBmp = (h.prevCaptureBitmap != null && !h.prevCaptureBitmap.isRecycled())
                    ? h.prevCaptureBitmap : bmp;
            if (boundOldBitmap != oldBmp) {
                boundOldBitmap = oldBmp;
                oldBitmapShader = new BitmapShader(oldBmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                try {
                    shader.setInputBuffer("uTexOld", oldBitmapShader);
                } catch (Throwable e) {
                    shader.setInputShader("uTexOld", oldBitmapShader);
                }
            }
            getLocationInWindow(loc);
            h.getLocationInWindow(hostLoc);
            float ox = loc[0] - hostLoc[0];
            float oy = loc[1] - hostLoc[1];

            shader.setFloatUniform("uSize", w, ht);
            shader.setFloatUniform("uOrigin", ox, oy);
            shader.setFloatUniform("uCapScale", GlassHostLayout.CAPTURE_SCALE);
            shader.setFloatUniform("uCapSize", bmp.getWidth(), bmp.getHeight());
            shader.setFloatUniform("uRadius", radius);
            shader.setFloatUniform("uDensity", density);
            shader.setFloatUniform("uTint",
                    Color.red(tintColor) / 255f, Color.green(tintColor) / 255f,
                    Color.blue(tintColor) / 255f, Color.alpha(tintColor) / 255f);
            shader.setFloatUniform("uOptics",
                    dp(getContext(), refractionDp) * intensity,
                    dp(getContext(), bevelDp),
                    dp(getContext(), frostDp) * Math.min(intensity, 1.6f),
                    saturation);
            shader.setFloatUniform("uFx", materialize, rim, haze, contrast);
            shader.setFloatUniform("uGlow", glowX, glowY, glowStrength,
                    dp(getContext(), dispersionDp));
            float rw = rectW > 0 ? rectW : w;
            float rh = rectH > 0 ? rectH : ht;
            shader.setFloatUniform("uRect", rectW > 0 ? rectX : 0f, rectH > 0 ? rectY : 0f, rw, rh);
            shader.setFloatUniform("uGoo", gooCx, gooCy, gooR, gooK);

            // 背后亮度：5 点采样目标值，时间常数 0.3s 的 lerp 平滑，捕获/滚动都不跳
            float cs = GlassHostLayout.CAPTURE_SCALE;
            float pcx = (ox + (rectW > 0 ? rectX : 0f) + rw / 2f) * cs;
            float pcy = (oy + (rectH > 0 ? rectY : 0f) + rh / 2f) * cs;
            float pqx = rw * 0.275f * cs, pqy = rh * 0.275f * cs;
            long nowMs = SystemClock.uptimeMillis();
            float targetBehind;
            if (cachedTargetBehind >= 0f && nowMs - lastSampleMs < 250) {
                targetBehind = cachedTargetBehind; // 采样节流：250ms 内复用
            } else {
                lastSampleMs = nowMs;
                targetBehind = cachedTargetBehind = lumaPixel(bmp, pcx, pcy) * 0.4f
                        + lumaPixel(bmp, pcx - pqx, pcy - pqy) * 0.15f
                        + lumaPixel(bmp, pcx + pqx, pcy - pqy) * 0.15f
                        + lumaPixel(bmp, pcx - pqx, pcy + pqy) * 0.15f
                        + lumaPixel(bmp, pcx + pqx, pcy + pqy) * 0.15f;
            }
            if (smoothedBehind < 0f) {
                smoothedBehind = targetBehind;
            } else {
                double dt = Math.min((nowMs - lastBehindMs) / 1000.0, 0.05);
                double alpha = 1.0 - Math.exp(-dt / 0.65);
                smoothedBehind += (targetBehind - smoothedBehind) * (float) alpha;
            }
            lastBehindMs = nowMs;
            // 捕获图交叉淡化进度（500ms，与捕获间隔一致，淡化走完才下一次捕获，防闪）
            float mixAmt = (h.captureSwapMs == 0 || oldBmp == bmp) ? 1f
                    : Math.min(1f, (nowMs - h.captureSwapMs) / 700f);
            shader.setFloatUniform("uMix", mixAmt);
            shader.setFloatUniform("uBehind", smoothedBehind);
            if (mixAmt < 1f) {
                postInvalidateDelayed(33); // 只为交叉淡化续帧；亮度平滑不单独驱动重绘
            }
            paint.setShader(shader);
            canvas.drawRect(0, 0, w, ht, paint);
            paint.setShader(null);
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
