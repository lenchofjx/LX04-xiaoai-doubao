package local.lx04.doubao.screen;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.Handler;
import android.os.Looper;
import android.util.AttributeSet;
import android.view.View;

/** 全屏大眼睛表情：整屏即脸，青色圆环眼 + 白色眼珠 + 青色微笑弧，8 种情绪 + 10 状态联动，纯 Canvas 零依赖。 */
public final class RobotFaceView extends View {
    private static final int BG = Color.parseColor("#08131E");
    private static final int CYAN = Color.parseColor("#5FE0E0");
    private static final int WHITE = Color.parseColor("#FFFFFF");
    private static final int DIM = Color.parseColor("#335061");
    private static final int SAD_CYAN = Color.parseColor("#4D9FB8");
    private static final int ANGRY = Color.parseColor("#FF7A6B");
    private static final int BLUSH = Color.parseColor("#7FE4D8");

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path mouth = new Path();
    private final Handler handler = new Handler(Looper.getMainLooper());

    private String state = "standby";
    private String emotion = "neutral";
    /** 0..100，来自 UiBridge 的 100ms 音频电平；超时自动归零。 */
    private int level = 0;
    private float smoothLevel = 0f;
    private long lastLevelAt = 0L;
    private long blinkUntil = 0L;
    private long nextBlinkAt = 0L;
    private long giggleUntil = 0L;
    private float gazeX = 0f, gazeY = 0f;
    /** 情绪参数平滑，避免关键词/语气切换时表情硬跳。 */
    private float smSx = 1f, smSy = 1f, smHalo = 0.28f, smSmile = 1f;
    private float phase = 0f;
    private boolean paused = false;
    private boolean lowRam = false;

    public RobotFaceView(Context context) { this(context, null); }
    public RobotFaceView(Context context, AttributeSet attrs) {
        super(context, attrs);
        setBackgroundColor(BG);
        nextBlinkAt = System.currentTimeMillis() + 1800L;
    }

    public void setState(String next) {
        String value = next == null ? "standby" : next;
        if (!value.equals(state)) {
            state = value;
            if ("interrupting".equals(value)) blinkUntil = System.currentTimeMillis() + 160L;
            invalidate();
        }
    }

    public void setEmotion(String next) {
        String value = next == null ? "neutral" : next;
        if (!value.equals(emotion)) {
            emotion = value;
            invalidate();
        }
    }

    public void setLevel(int value) {
        level = Math.max(0, Math.min(100, value));
        lastLevelAt = System.currentTimeMillis();
    }

    /** 点击机器人时的俏皮反馈：快速双眨 + 微笑弧上扬。 */
    public void giggle() {
        giggleUntil = System.currentTimeMillis() + 380L;
        blinkUntil = System.currentTimeMillis() + 130L;
        invalidate();
    }

    public void setLowRam(boolean value) { lowRam = value; }

    public void setPaused(boolean value) {
        paused = value;
        handler.removeCallbacks(frame);
        if (!paused) handler.postDelayed(frame, 50L);
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        handler.postDelayed(frame, 50L);
    }

    @Override protected void onDetachedFromWindow() {
        handler.removeCallbacks(frame);
        super.onDetachedFromWindow();
    }

    private final Runnable frame = new Runnable() {
        @Override public void run() {
            if (paused || !isShown()) return;
            long now = System.currentTimeMillis();
            if (now - lastLevelAt > 350L) level = 0;
            smoothLevel += (level - smoothLevel) * 0.35f;
            if (now >= nextBlinkAt) {
                if ("standby".equals(state) || "listening".equals(state) || "need_key".equals(state)) {
                    blinkUntil = now + 140L;
                }
                nextBlinkAt = now + 2600L + (long) (Math.random() * 3200L);
            }
            phase += 0.14f;
            invalidate();
            long delay = lowRam ? 83L : ("standby".equals(state) ? 100L : 50L);
            handler.postDelayed(this, delay);
        }
    };

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth(), h = getHeight();
        if (w < 10f || h < 10f) return;
        canvas.drawColor(BG);

        long now = System.currentTimeMillis();
        float lv = smoothLevel / 100f;
        float cx1 = w * 0.2875f, cx2 = w * 0.7125f, cy = h * 0.44f;
        float r = Math.min(h * 0.26f, w * 0.13f);
        float stroke = Math.max(3f, h * 0.019f);
        float blink = now < blinkUntil ? 0.10f : 1f;
        float giggle = now < giggleUntil ? 1f : 0f;

        float scaleX = 1f, scaleY = blink, halo = 0.28f, smile = 1f;
        float targetGazeX = 0f, targetGazeY = 0f;
        int ringColor = CYAN;
        int mouthShape = 0; // 0=微笑弧 1=下弯弧 2=O 形 3=大张口
        float pupilScale = 1f;
        boolean happyEye = false, brows = false, blush = false;

        if ("connecting".equals(state)) {
            scaleX = scaleY = 1.04f;
            halo = 0.30f + 0.18f * (float) Math.sin(phase * 0.7f);
            targetGazeY = -r * 0.08f;
        } else if ("listening".equals(state)) {
            scaleX = scaleY = 1f + lv * 0.06f;
            halo = 0.28f + lv * 0.22f;
            targetGazeY = -r * 0.12f;
        } else if ("thinking".equals(state)) {
            scaleY = 0.72f * blink;
            halo = 0.20f;
            smile = 0.62f;
            targetGazeX = (float) Math.sin(phase * 0.55f) * r * 0.18f;
        } else if ("speaking".equals(state)) {
            scaleX = scaleY = 1f + lv * 0.07f + giggle * 0.04f;
            halo = 0.28f + lv * 0.30f;
            smile = 1.2f + lv * 0.5f + giggle * 0.2f;
        } else if ("interrupting".equals(state)) {
            halo = 0.24f;
        } else if ("switching".equals(state)) {
            scaleX = scaleY = 0.84f;
            halo = 0.10f;
        } else if ("stopped".equals(state) || "error".equals(state)) {
            scaleX = scaleY = "error".equals(state) ? 1.08f : 0.12f;
            halo = "error".equals(state) ? 0.18f : 0.08f;
            ringColor = DIM;
        } else if ("need_key".equals(state)) {
            scaleY = 0.35f * blink;
            halo = 0.14f;
            smile = 0.8f;
            if ((System.currentTimeMillis() / 700L) % 2L == 0L) scaleX = 0.12f;
        } else {
            scaleX = scaleY = 1f + 0.012f * (float) Math.sin(phase * 0.4f) + giggle * 0.04f;
            halo = 0.26f + 0.04f * (float) Math.sin(phase * 0.4f);
            targetGazeX = (float) Math.sin(phase * 0.22f) * r * 0.08f;
            targetGazeY = (float) Math.cos(phase * 0.17f) * r * 0.05f;
        }

        // ---- 情绪叠加：说话过程中按文本关键词 + 语气韵律动态变化 ----
        if ("happy".equals(emotion)) {
            happyEye = true; blush = true;
            scaleX = 1.06f; scaleY = 0.68f;
            halo = 0.42f + lv * 0.25f;
            smile = 1.45f + lv * 0.35f;
            targetGazeY = -r * 0.06f;
            scaleY += (float) Math.sin(phase * 0.8f) * 0.06f;
        } else if ("sad".equals(emotion)) {
            ringColor = SAD_CYAN;
            scaleX = 0.94f; scaleY = 0.72f;
            halo = 0.12f;
            smile = 0.95f;
            mouthShape = 1;
            targetGazeY = r * 0.22f;
            targetGazeX = (float) Math.sin(phase * 0.12f) * r * 0.04f;
        } else if ("excited".equals(emotion)) {
            blush = true;
            float pulse = 1f + 0.10f * (float) Math.sin(phase * 1.6f);
            scaleX = scaleY = 1.16f * pulse + lv * 0.08f;
            halo = 0.55f + lv * 0.30f;
            smile = 1.6f + lv * 0.7f;
            pupilScale = 1.22f;
            targetGazeY = -r * 0.12f + (float) Math.sin(phase * 1.6f) * r * 0.08f;
            mouthShape = 3;
        } else if ("anxious".equals(emotion)) {
            brows = true;
            float jitter = (float) Math.sin(phase * 2.6f) * 0.035f;
            scaleX = 1.03f; scaleY = 0.92f + jitter;
            halo = 0.38f + lv * 0.20f;
            smile = 0.85f + lv * 0.55f;
            targetGazeX = (float) Math.sin(phase * 1.5f) * r * 0.24f;
            targetGazeY = r * 0.04f;
        } else if ("surprised".equals(emotion)) {
            scaleX = scaleY = 1.28f;
            halo = 0.48f;
            smile = 0.7f;
            pupilScale = 1.28f;
            mouthShape = 2;
            targetGazeY = -r * 0.06f;
        } else if ("gentle".equals(emotion)) {
            happyEye = true;
            scaleX = 1.02f; scaleY = 0.76f + 0.03f * (float) Math.sin(phase * 0.3f);
            halo = 0.18f;
            smile = 0.72f;
            targetGazeY = r * 0.06f;
        } else if ("angry".equals(emotion)) {
            ringColor = ANGRY;
            brows = true;
            scaleX = 0.96f; scaleY = 0.82f + 0.02f * (float) Math.sin(phase * 2.2f);
            halo = 0.50f + lv * 0.20f;
            smile = 0.90f;
            mouthShape = 1;
            targetGazeX = 0f;
            targetGazeY = r * 0.05f;
        }

        smSx += (scaleX - smSx) * 0.22f;
        smSy += (scaleY - smSy) * 0.22f;
        smHalo += (halo - smHalo) * 0.22f;
        smSmile += (smile - smSmile) * 0.22f;
        gazeX += (targetGazeX - gazeX) * 0.16f;
        gazeY += (targetGazeY - gazeY) * 0.16f;

        if (blush && !lowRam) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(BLUSH);
            paint.setAlpha(46);
            canvas.drawOval(cx1 - r * 1.35f, cy + r * 0.72f, cx1 - r * 0.55f, cy + r * 1.02f, paint);
            canvas.drawOval(cx2 + r * 0.55f, cy + r * 0.72f, cx2 + r * 1.35f, cy + r * 1.02f, paint);
            paint.setAlpha(255);
        }
        if (brows) {
            boolean angry = "angry".equals(emotion);
            paint.setStyle(Paint.Style.STROKE);
            paint.setColor(angry ? ANGRY : ringColor);
            paint.setStrokeWidth(stroke * (angry ? 0.95f : 0.65f));
            paint.setStrokeCap(Paint.Cap.ROUND);
            float outerY = angry ? cy - r * 1.30f : cy - r * 1.42f;
            float innerY = angry ? cy - r * 0.98f : cy - r * 1.18f;
            canvas.drawLine(cx1 - r * 0.62f, outerY, cx1 + r * 0.48f, innerY, paint);
            canvas.drawLine(cx2 + r * 0.62f, outerY, cx2 - r * 0.48f, innerY, paint);
        }

        drawEye(canvas, cx1, cy, r, stroke, smSx, smSy, smHalo, ringColor,
                gazeX, gazeY, blink, pupilScale, happyEye);
        drawEye(canvas, cx2, cy, r, stroke, smSx, smSy, smHalo, ringColor,
                gazeX, gazeY, blink, pupilScale, happyEye);

        float mx = w * 0.5f;
        float my = cy + r * 1.06f;
        float mw = Math.min(w * 0.18f, r * 0.78f) * smSmile;
        float mh = mw * (0.34f + lv * 0.55f);
        paint.setStyle(Paint.Style.STROKE);
        paint.setColor(ringColor);
        paint.setStrokeWidth(stroke);
        paint.setStrokeCap(Paint.Cap.ROUND);
        mouth.reset();
        if (mouthShape == 2) {
            canvas.drawCircle(mx, my + mh * 0.25f, Math.max(stroke * 1.4f, mw * 0.24f), paint);
        } else if (mouthShape == 1 || "error".equals(state) || "switching".equals(state)) {
            mouth.moveTo(mx - mw * 0.5f, my + mh * 0.2f);
            mouth.quadTo(mx, my - mh * 0.35f, mx + mw * 0.5f, my + mh * 0.2f);
        } else if (mouthShape == 3) {
            mouth.moveTo(mx - mw * 0.5f, my);
            mouth.quadTo(mx, my + mh * 1.55f, mx + mw * 0.5f, my);
            canvas.drawPath(mouth, paint);
            paint.setStyle(Paint.Style.FILL);
            paint.setAlpha(90);
            canvas.drawCircle(mx, my + mh * 0.78f, mw * 0.20f, paint);
            paint.setAlpha(255);
            paint.setStyle(Paint.Style.STROKE);
        } else {
            mouth.moveTo(mx - mw * 0.5f, my);
            mouth.quadTo(mx, my + mh, mx + mw * 0.5f, my);
        }
        canvas.drawPath(mouth, paint);
    }

    private void drawEye(Canvas canvas, float cx, float cy, float r, float stroke,
                         float sx, float sy, float halo, int ringColor,
                         float gx, float gy, float blink, float pupilScale, boolean happyEye) {
        float rx = r * sx, ry = r * sy;
        paint.setColor(ringColor);
        paint.setAlpha((int) (halo * 255f));
        paint.setStrokeWidth(Math.max(1f, stroke * 0.22f));
        paint.setStyle(Paint.Style.STROKE);
        canvas.drawOval(cx - rx - stroke * 1.2f, cy - ry - stroke * 1.2f,
                        cx + rx + stroke * 1.2f, cy + ry + stroke * 1.2f, paint);
        paint.setAlpha(255);
        paint.setStrokeWidth(stroke * (0.92f + smoothLevel / 100f * 0.16f));
        if (happyEye && blink > 0.5f) {
            // 弯月笑眼：只画下半弧，上缘自然向上弯起
            paint.setStrokeCap(Paint.Cap.ROUND);
            canvas.drawArc(cx - rx, cy - ry * 0.55f, cx + rx, cy + ry * 1.45f,
                    15f, 150f, false, paint);
        } else {
            canvas.drawOval(cx - rx, cy - ry, cx + rx, cy + ry, paint);
        }

        if (blink > 0.5f) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(WHITE);
            float pr = r * 0.23f * pupilScale;
            float px = cx + gx - r * 0.24f;
            float py = cy + gy - r * 0.30f;
            canvas.drawCircle(px, py, pr, paint);
        }
    }
}
