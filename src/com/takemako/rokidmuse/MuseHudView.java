package com.takemako.rokidmuse;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.view.View;

/**
 * Renders the StopWatch-style 64x64 procedural Muse pixel character centered on the Rokid 480x640 HUD,
 * complete with lip-sync speaking animation, hand gestures, sparkles, thought dots, and music note indicator.
 */
final class MuseHudView extends View {
    enum Mode {
        BOOT,
        IDLE,
        CONNECTING,
        LISTENING,
        THINKING,
        SPEAKING,
        PAIRING,
        ERROR
    }

    private final MusePixelAvatar avatar = new MusePixelAvatar(192);
    private final Paint bmpPaint = new Paint();
    private final Paint notePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Rect srcRect = new Rect(0, 0, 192, 192);
    private final Rect dstRect = new Rect();

    private final long startMs = SystemClock.uptimeMillis();
    private long modeChangedMs = startMs;
    private Mode mode = Mode.BOOT;
    private float micLevel = 0f;
    private float smoothLevel = 0f;

    MuseHudView(Context context) {
        super(context);
        bmpPaint.setFilterBitmap(false);
        bmpPaint.setDither(false);

        notePaint.setColor(0xFF00FF44);
        notePaint.setTextSize(34f);
        notePaint.setTypeface(Typeface.DEFAULT_BOLD);

        ringPaint.setColor(0xFF007722);
        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeWidth(2.5f);
    }

    void setMode(Mode m) {
        if (this.mode != m) {
            this.mode = m;
            this.modeChangedMs = SystemClock.uptimeMillis();
            invalidate();
        }
    }

    Mode getMode() {
        return mode;
    }

    void setAudioLevel(float lv) {
        this.micLevel = Math.max(0f, Math.min(1f, lv));
    }

    void tick() {
        invalidate();
    }

    private int toAvatarMode() {
        switch (mode) {
            case BOOT:
                return MusePixelAvatar.MODE_BOOT;
            case LISTENING:
                return MusePixelAvatar.MODE_LISTENING;
            case THINKING:
            case CONNECTING:
            case PAIRING:
                return MusePixelAvatar.MODE_THINKING;
            case SPEAKING:
                return MusePixelAvatar.MODE_SPEAKING;
            case ERROR:
                return MusePixelAvatar.MODE_ERROR;
            case IDLE:
            default:
                return MusePixelAvatar.MODE_IDLE;
        }
    }

    @Override
    protected void onDraw(Canvas c) {
        super.onDraw(c);
        int w = getWidth();
        int h = getHeight();
        c.drawColor(0xFF000000);

        long now = SystemClock.uptimeMillis();
        float t = (now - startMs) / 1000.0f;
        float modeT = (now - modeChangedMs) / 1000.0f;

        float targetLevel;
        if (mode == Mode.LISTENING) {
            targetLevel = micLevel;
        } else if (mode == Mode.SPEAKING) {
            // Organic speech syllable cadence so the character visibly talks & gestures
            double syll =
                    0.45
                            + 0.30 * Math.sin(t * 13.5)
                            + 0.20 * Math.sin(t * 21.0 + 1.1)
                            + 0.15 * Math.cos(t * 6.5);
            targetLevel = (float) Math.max(0.12, Math.min(1.0, syll));
        } else {
            targetLevel = 0f;
        }
        smoothLevel = smoothLevel * 0.55f + targetLevel * 0.45f;

        float happy = (mode == Mode.IDLE && modeT < 1.8f && t > 3.0f) ? Math.max(0f, 1f - modeT / 1.8f) : 0f;

        avatar.render(toAvatarMode(), t, modeT, smoothLevel, happy);
        Bitmap bmp = avatar.getBitmap();

        int drawSize = Math.min(w - 16, h - 8);
        // Snap to clean size around 192px for crisp retro pixels
        int left = (w - drawSize) / 2;
        int top = (h - drawSize) / 2;
        dstRect.set(left, top, left + drawSize, top + drawSize);
        c.drawBitmap(bmp, srcRect, dstRect, bmpPaint);

        // Floating music note badge (♪) on upper-right while speaking, just like M5Stack StopWatch!
        if (mode == Mode.SPEAKING) {
            float bounce = (float) Math.sin(t * 7.5) * 5f;
            c.drawText("♪", left + drawSize + 8f, top + 40f + bounce, notePaint);
        } else if (mode == Mode.LISTENING) {
            float pulse = (float) (0.5 + 0.5 * Math.sin(t * 10.0));
            ringPaint.setAlpha((int) (100 + 155 * pulse));
            c.drawCircle(left + drawSize + 22f, top + 28f, 9f + pulse * 4f, ringPaint);
        }
    }
}
