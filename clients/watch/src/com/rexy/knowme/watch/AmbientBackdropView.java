package com.rexy.knowme.watch;

import android.animation.TimeAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.os.Build;
import android.view.View;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * 60fps ambient fluid & particle backdrop for 480x480 circular AMOLED watch screen.
 * Uses Android 13+/15 native GPU AGSL RuntimeShader when available, with smooth Canvas fallback.
 * Strictly pauses on onPause() so screen-off power draw is zero.
 */
final class AmbientBackdropView extends View {
    private static final String AGSL_DEEP_SEA =
        "uniform float2 uRes;\n" +
        "uniform float uTime;\n" +
        "half4 main(float2 fragCoord) {\n" +
        "  float2 uv = fragCoord / uRes;\n" +
        "  float2 p = uv - 0.5;\n" +
        "  float2 b1 = float2(0.5 + cos(uTime * 0.45) * 0.20, 0.36 + sin(uTime * 0.36) * 0.14);\n" +
        "  float2 b2 = float2(0.48 + sin(uTime * 0.32) * 0.22, 0.68 + cos(uTime * 0.40) * 0.12);\n" +
        "  float d1 = exp(-dot(uv - b1, uv - b1) * 7.5);\n" +
        "  float d2 = exp(-dot(uv - b2, uv - b2) * 6.5);\n" +
        "  float vig = smoothstep(0.60, 0.12, length(p));\n" +
        "  float3 col = float3(0.015, 0.065, 0.070)\n" +
        "    + float3(0.16, 0.72, 0.62) * d1 * 0.42\n" +
        "    + float3(0.08, 0.44, 0.52) * d2 * 0.38;\n" +
        "  col *= (0.65 + 0.35 * vig);\n" +
        "  return half4(col, 1.0);\n" +
        "}";

    private static final String AGSL_SUNSET =
        "uniform float2 uRes;\n" +
        "uniform float uTime;\n" +
        "half4 main(float2 fragCoord) {\n" +
        "  float2 uv = fragCoord / uRes;\n" +
        "  float2 c1 = float2(0.5 + cos(uTime * 0.42) * 0.14, 0.82 + sin(uTime * 0.65) * 0.06);\n" +
        "  float2 c2 = float2(0.45 + sin(uTime * 0.3) * 0.18, 0.55 + cos(uTime * 0.35) * 0.08);\n" +
        "  float d1 = exp(-dot(uv - c1, uv - c1) * 5.2);\n" +
        "  float d2 = exp(-dot(uv - c2, uv - c2) * 8.0);\n" +
        "  float3 col = float3(0.075, 0.042, 0.028)\n" +
        "    + float3(0.95, 0.52, 0.22) * d1 * 0.55\n" +
        "    + float3(0.75, 0.34, 0.18) * d2 * 0.22;\n" +
        "  return half4(col, 1.0);\n" +
        "}";

    private static final class Star {
        float x, y, r, phase, speed;
    }

    private static final class Burst {
        float x, y, vx, vy, r, life, decay;
        int color;
    }

    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF arcRect = new RectF();
    private final List<Star> stars = new ArrayList<>();
    private final List<Burst> bursts = new ArrayList<>();
    private final Random rng = new Random();

    private TimeAnimator animator;
    private Object deepShader;
    private Object sunsetShader;

    private String theme = WatchStore.THEME_DEEP_SEA;
    private boolean homeMode = true;
    private float startBpm = 72f;
    private float elapsedSec = 0f;
    private float revealSec = 0f;

    AmbientBackdropView(Context ctx) {
        super(ctx);
        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeCap(Paint.Cap.ROUND);
        for (int i = 0; i < 42; i++) {
            Star s = new Star();
            s.x = rng.nextFloat();
            s.y = rng.nextFloat();
            s.r = 1.1f + rng.nextFloat() * 2.1f;
            s.phase = rng.nextFloat() * 6.283f;
            s.speed = 0.014f + rng.nextFloat() * 0.024f;
            stars.add(s);
        }
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                deepShader = Api33.createShader(AGSL_DEEP_SEA);
                sunsetShader = Api33.createShader(AGSL_SUNSET);
            } catch (RuntimeException | LinkageError ignored) {
                deepShader = null;
                sunsetShader = null;
            }
        }
    }

    void configure(String theme, boolean homeMode, float startBpm) {
        this.theme = theme != null ? theme : WatchStore.THEME_DEEP_SEA;
        this.homeMode = homeMode;
        this.startBpm = startBpm > 30f ? startBpm : 72f;
        this.revealSec = elapsedSec;
        invalidate();
    }

    void burst(float nx, float ny, int color, int count) {
        float cx = getWidth() * nx;
        float cy = getHeight() * ny;
        for (int i = 0; i < count; i++) {
            Burst b = new Burst();
            double ang = (Math.PI * 2.0 * i) / count + (rng.nextFloat() - 0.5f) * 0.4;
            float spd = 2.0f + rng.nextFloat() * 5.2f;
            b.x = cx;
            b.y = cy;
            b.vx = (float) Math.cos(ang) * spd;
            b.vy = (float) Math.sin(ang) * spd - 0.8f;
            b.r = 2.2f + rng.nextFloat() * 3.0f;
            b.life = 1f;
            b.decay = 0.022f + rng.nextFloat() * 0.018f;
            b.color = color;
            bursts.add(b);
        }
    }

    void startMotion() {
        if (animator != null && animator.isRunning()) return;
        animator = new TimeAnimator();
        animator.setTimeListener((animation, totalTime, deltaTime) -> {
            elapsedSec += Math.min(0.05f, deltaTime / 1000f);
            stepParticles(Math.min(0.05f, deltaTime / 1000f));
            invalidate();
        });
        animator.start();
    }

    void stopMotion() {
        if (animator != null) {
            animator.cancel();
            animator.setTimeListener(null);
            animator = null;
        }
    }

    private void stepParticles(float dt) {
        if (WatchStore.THEME_MIDNIGHT.equals(theme)) {
            for (Star s : stars) {
                s.y -= s.speed * dt;
                if (s.y < 0.02f) {
                    s.y = 0.98f;
                    s.x = rng.nextFloat();
                }
            }
        }
        for (int i = bursts.size() - 1; i >= 0; i--) {
            Burst b = bursts.get(i);
            b.x += b.vx;
            b.y += b.vy;
            b.vx *= 0.95f;
            b.vy *= 0.95f;
            b.life -= b.decay;
            if (b.life <= 0f) bursts.remove(i);
        }
    }

    @Override protected void onDraw(Canvas canvas) {
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        float scale = Math.min(w, h) / 480f;
        float cx = w / 2f, cy = h / 2f;
        float r = 223f * scale;
        arcRect.set(cx - r, cy - r, cx + r, cy + r);
        float sinceReveal = Math.max(0f, elapsedSec - revealSec);

        if (WatchStore.THEME_DEEP_SEA.equals(theme)) {
            drawDeepSea(canvas, w, h, cx, cy, r, scale, sinceReveal);
        } else if (WatchStore.THEME_MIDNIGHT.equals(theme)) {
            drawMidnight(canvas, w, h, cx, cy, scale, sinceReveal);
        } else if (WatchStore.THEME_SUNSET.equals(theme)) {
            drawSunset(canvas, w, h, scale);
        } else {
            drawGoldEditorial(canvas, w, h, cx, cy, scale, sinceReveal);
        }

        // Draw burst micro-particles on top of backdrop
        for (Burst b : bursts) {
            dotPaint.setColor(b.color);
            dotPaint.setAlpha(Math.max(0, Math.min(255, Math.round(b.life * 255))));
            canvas.drawCircle(b.x, b.y, b.r * scale * b.life, dotPaint);
        }
    }

    private void drawDeepSea(Canvas c, int w, int h, float cx, float cy, float r, float scale, float sinceReveal) {
        if (Build.VERSION.SDK_INT >= 33 && deepShader != null) {
            Api33.applyUniforms(deepShader, w, h, elapsedSec);
            bgPaint.setShader((Shader) deepShader);
            c.drawRect(0, 0, w, h, bgPaint);
            bgPaint.setShader(null);
        } else {
            c.drawColor(0xff041213);
            bgPaint.setShader(new RadialGradient(
                cx + (float) Math.cos(elapsedSec * 0.45) * 65f * scale,
                cy - 55f * scale + (float) Math.sin(elapsedSec * 0.35) * 45f * scale,
                210f * scale, 0x3838ceb2, 0x00041213, Shader.TileMode.CLAMP));
            c.drawRect(0, 0, w, h, bgPaint);
            bgPaint.setShader(null);
        }

        // Heartbeat-guided calming ring: eases from startBpm down to 64 bpm over 6 seconds
        float guidedBpm = homeMode
            ? startBpm
            : Math.max(64f, startBpm - Math.min(1f, sinceReveal / 6f) * (startBpm - 64f));
        float freq = guidedBpm / 60f;
        float beat = (float) Math.pow(0.5 + 0.5 * Math.sin(elapsedSec * Math.PI * 2.0 * freq), 2.0);

        ringPaint.setColor(0x2278edc8);
        ringPaint.setStrokeWidth(4.5f * scale);
        c.drawCircle(cx, cy, r, ringPaint);

        int alpha = Math.round((0.36f + beat * 0.56f) * 255);
        ringPaint.setColor(Color.argb(alpha, 120, 237, 200));
        ringPaint.setStrokeWidth((4.5f + beat * 3.5f) * scale);
        float shift = (float) Math.sin(elapsedSec * 0.4) * 14f;
        c.drawArc(arcRect, -128f + shift, 196f, false, ringPaint);

        if (homeMode) {
            double ang = elapsedSec * 0.55 - Math.PI / 2.0;
            float px = cx + (float) Math.cos(ang) * r;
            float py = cy + (float) Math.sin(ang) * r;
            dotPaint.setColor(0x5578edc8);
            c.drawCircle(px, py, 10f * scale, dotPaint);
            dotPaint.setColor(0xffd2fff0);
            c.drawCircle(px, py, 4.5f * scale, dotPaint);
        }
    }

    private void drawMidnight(Canvas c, int w, int h, float cx, float cy, float scale, float sinceReveal) {
        bgPaint.setShader(new RadialGradient(cx, cy * 0.62f, 270f * scale,
            0xff18224e, 0xff050816, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, bgPaint);
        bgPaint.setShader(null);

        for (Star s : stars) {
            float twinkle = 0.25f + 0.65f * (0.5f + 0.5f * (float) Math.sin(elapsedSec * 1.9f + s.phase));
            dotPaint.setColor(Color.argb(Math.round(twinkle * 255), 220, 232, 255));
            c.drawCircle(s.x * w, s.y * h, s.r * scale, dotPaint);
        }

        float prog = Math.min(1f, sinceReveal / 1.1f);
        ringPaint.setColor(0xbbffe0a6);
        ringPaint.setStrokeWidth(4.5f * scale);
        c.drawArc(arcRect, -82f, 114f * prog, false, ringPaint);
    }

    private void drawSunset(Canvas c, int w, int h, float scale) {
        if (Build.VERSION.SDK_INT >= 33 && sunsetShader != null) {
            Api33.applyUniforms(sunsetShader, w, h, elapsedSec);
            bgPaint.setShader((Shader) sunsetShader);
            c.drawRect(0, 0, w, h, bgPaint);
            bgPaint.setShader(null);
        } else {
            c.drawColor(0xff140c08);
            bgPaint.setShader(new RadialGradient(
                w * 0.5f, h * 0.85f, 280f * scale,
                0x66ff9e52, 0x00140c08, Shader.TileMode.CLAMP));
            c.drawRect(0, 0, w, h, bgPaint);
            bgPaint.setShader(null);
        }
        float glow = 0.36f + 0.22f * (float) Math.sin(elapsedSec * 1.3f);
        ringPaint.setColor(Color.argb(Math.round(glow * 255), 255, 186, 120));
        ringPaint.setStrokeWidth(4f * scale);
        c.drawArc(arcRect, 24f, 132f, false, ringPaint);
    }

    private void drawGoldEditorial(Canvas c, int w, int h, float cx, float cy, float scale, float sinceReveal) {
        c.drawColor(0xff070707);
        bgPaint.setShader(new RadialGradient(cx, cy, 220f * scale,
            0x1ae6c98a, 0x00000000, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, bgPaint);
        bgPaint.setShader(null);

        float prog = Math.min(1f, sinceReveal / 0.9f);
        float innerR = 210f * scale;
        RectF inner = new RectF(cx - innerR, cy - innerR, cx + innerR, cy + innerR);
        ringPaint.setColor(0x88e6c98a);
        ringPaint.setStrokeWidth(1.8f * scale);
        c.drawArc(inner, -148f, 116f * prog, false, ringPaint);
        c.drawArc(inner, 32f, 116f * prog, false, ringPaint);

        // Top & bottom champagne-gold vertical hairlines
        float lineH = 30f * scale * prog;
        c.drawLine(cx, 24f * scale, cx, 24f * scale + lineH, ringPaint);
        c.drawLine(cx, h - 24f * scale - lineH, cx, h - 24f * scale, ringPaint);
    }

    private static final class Api33 {
        static Object createShader(String agsl) {
            return new RuntimeShader(agsl);
        }
        static void applyUniforms(Object shaderObj, float w, float h, float timeSec) {
            RuntimeShader rs = (RuntimeShader) shaderObj;
            rs.setFloatUniform("uRes", w, h);
            rs.setFloatUniform("uTime", timeSec);
        }
    }
}
