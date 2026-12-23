// Copyright (c) Meta Platforms, Inc. and affiliates.
// Java port of muse-gadget-sdk/esp32/avatar/muse_pixel.c (Apache-2.0).
// Procedural 64x64 pixel avatar rendering optimized for Rokid Glasses green Micro-LED.
package com.takemako.rokidmuse;

import android.graphics.Bitmap;
import java.util.Arrays;

final class MusePixelAvatar {
    static final int MODE_BOOT = 0;
    static final int MODE_IDLE = 1;
    static final int MODE_LISTENING = 2;
    static final int MODE_THINKING = 3;
    static final int MODE_SPEAKING = 4;
    static final int MODE_ERROR = 5;
    static final int MODE_OFF = 6;

    static final int W = 64;
    static final int H = 64;
    private static final float TAU = 6.2831853f;

    private static final int C_BG = 0, C_OUT = 1, C_OUT2 = 2, C_BD = 3, C_BM = 4, C_BL = 5, C_BH = 6,
            C_RIM = 7, C_SKIND = 8, C_SKIN = 9, C_SKINL = 10, C_IRIS = 11, C_SHINE = 12,
            C_BROW = 13, C_BLUSH = 14, C_BLUSHD = 15, C_MOUTH = 16, C_TONGUE = 17,
            C_G0 = 18, C_G1 = 19, C_G2 = 20, C_G3 = 21, C_AURA1 = 22, C_AURA2 = 23,
            C_SPK = 24, C_ACC = 25, C_SHADOW = 26, C_HEART = 27, C_WHITE = 28, C_COUNT = 29;

    private static final int M_NONE = 0, M_BODY = 1, M_ARM = 2, M_FOOT = 3, M_FACE = 4;
    private static final int EYES_NORMAL = 0, EYES_WIDE = 1, EYES_HAPPY = 2, EYES_X = 3;
    private static final int MOUTH_SMILE = 0, MOUTH_O = 1, MOUTH_HMM = 2, MOUTH_TALK = 3,
            MOUTH_GRIN = 4, MOUTH_FLAT = 5;

    private static final int Q = 12;
    private static final int ONE = 1 << Q;
    private static final int POW_LUT_N = 256;
    private static final int POW_LUT_MAX_Q = qf(1.2f);
    private static final int SQRT_LUT_N = 1024;

    private static final int[][] BAYER4 = {
        {0, 8, 2, 10},
        {12, 4, 14, 6},
        {3, 11, 1, 9},
        {15, 7, 13, 5}
    };

    private static final int[][] SCHEMES_F = {
        {0xffffff, 0xcfe0ff, 0x8fa8ff, 0x5a5fe0}, // boot
        {0xf4e8ff, 0xc7a4ff, 0x9a6bff, 0x5b3fd9}, // idle
        {0xe8faff, 0x8fdcff, 0x3fa2ff, 0x2a5bd7}, // listening
        {0xffe6ff, 0xff9cf0, 0xd35bff, 0x7a2bd9}, // thinking
        {0xeafff4, 0x9ff5cf, 0x3fd9a0, 0x1f9a7a}, // speaking
        {0xffd6d6, 0xff6b6b, 0xc7304a, 0x6b1a3a}, // error
        {0xd8d4ff, 0x8f86d9, 0x5a4fb0, 0x2e2870}  // off
    };
    private static final int[] SCHEMES_ACC = {
        0xa9c0ff, 0xa77dff, 0x5cb8ff, 0xe07bff, 0x6ff0bf, 0xff5c5c, 0x7c72d0
    };

    private static final int[] FIXED = new int[C_COUNT];
    static {
        FIXED[C_BG] = 0x000000;
        FIXED[C_OUT] = 0x3a2b22;
        FIXED[C_OUT2] = 0x8c7560;
        FIXED[C_BD] = 0xae987e;
        FIXED[C_BM] = 0xcfbc9f;
        FIXED[C_BL] = 0xe6d7bd;
        FIXED[C_BH] = 0xf8eedc;
        FIXED[C_SKIND] = 0xe9cba4;
        FIXED[C_SKIN] = 0xf6dfbd;
        FIXED[C_SKINL] = 0xfdeed6;
        FIXED[C_IRIS] = 0x120d0b;
        FIXED[C_SHINE] = 0xffffff;
        FIXED[C_BROW] = 0x6b5444;
        FIXED[C_BLUSH] = 0xf4aaa0;
        FIXED[C_BLUSHD] = 0xea8f8e;
        FIXED[C_MOUTH] = 0x3a1f1a;
        FIXED[C_TONGUE] = 0xe86a7a;
        FIXED[C_SHADOW] = 0x16101f;
        FIXED[C_HEART] = 0xff4f8b;
        FIXED[C_WHITE] = 0xffffff;
    }

    private static final String[] STAMP_HAPPY = {".##.", "#..#"};
    private static final String[] STAMP_X = {"#..#", ".##.", ".##.", "#..#"};
    private static final String[] STAMP_SHUT = {"#..#", ".##."};
    private static final String[] STAMP_BEAD = {".##.", "#o##", "####", ".##."};
    private static final String[] STAMP_BIG = {".##.", "#o##", "#o##", "####", ".##."};
    private static final String[] STAMP_CHEEK = {".##.", "####", ".##."};
    private static final String[] STAMP_SMILE = {"#..#", ".##."};
    private static final String[] STAMP_O = {".##.", "#oo#", ".##."};
    private static final String[] STAMP_HMM = {"..#", "##."};
    private static final String[] STAMP_GRIN = {"#####", ".#o#.", "..#.."};
    private static final String[] STAMP_FLAT = {"##"};
    private static final String[] STAMP_HEART = {".#.#.", "#o###", "#####", ".###.", "..#.."};
    private static final String[] STAMP_BANG = {".##.", ".##.", ".##.", ".##.", "....", ".##."};

    private final short[] powDome = new short[POW_LUT_N + 1];
    private final short[] powBase = new short[POW_LUT_N + 1];
    private final short[] sqrtLut = new short[SQRT_LUT_N + 1];

    private final float[][] scheme = new float[5][3];
    private boolean schemeInit = false;
    private final int[] palArgb = new int[C_COUNT];
    private final int[] palDimArgb = new int[C_COUNT];
    private final byte[] fb = new byte[W * H];
    private final byte[] mask = new byte[W * H];

    private int rng = 0x9e3779b9;
    private float nextBlink = 1.5f, blinkStart = -10f, nextGaze = 1f;
    private float gx = 0f, gy = 0f, tgx = 0f, tgy = 0f, lastT = 0f;

    // Scratch structures
    private float jCx, jCy, jA, jB, jFx, jFy, jFa, jFb;
    private final float[] armX = new float[2], armY = new float[2], armAng = new float[2];
    private final float[] footX = new float[2], footY = new float[2], footAng = new float[2];
    private final int[] armQx = new int[2], armQy = new int[2], armQc = new int[2], armQs = new int[2],
            armQinvRx = new int[2], armQinvRy = new int[2], armQr = new int[2];
    private final int[] footQx = new int[2], footQy = new int[2], footQc = new int[2], footQs = new int[2],
            footQinvRx = new int[2], footQinvRy = new int[2], footQr = new int[2];

    private int rowV, rowInvA, rowVPow, rowFv, rowFv4;
    private short[] rowLut;
    private boolean rowBody;
    private int scUx, scLx, scLy;

    private final int outSize;
    private final int[] pixels;
    private final Bitmap bitmap;

    MusePixelAvatar(int outputSize) {
        this.outSize = outputSize;
        this.pixels = new int[outputSize * outputSize];
        this.bitmap = Bitmap.createBitmap(outputSize, outputSize, Bitmap.Config.ARGB_8888);

        for (int i = 0; i <= POW_LUT_N; i++) {
            double u = (double) i * POW_LUT_MAX_Q / POW_LUT_N / ONE;
            powDome[i] = (short) (Math.pow(u, 2.7) * ONE);
            powBase[i] = (short) (Math.pow(u, 3.6) * ONE);
        }
        for (int i = 0; i <= SQRT_LUT_N; i++) {
            sqrtLut[i] = (short) (Math.sqrt((double) i / SQRT_LUT_N) * ONE);
        }
    }

    Bitmap getBitmap() {
        return bitmap;
    }

    private static int qf(float v) {
        return (int) (v * ONE);
    }

    private static int iround(float v) {
        return (int) Math.floor(v + 0.5f);
    }

    private static float clampf(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static float fracf(float v) {
        return (float) (v - Math.floor(v));
    }

    private float frand() {
        rng ^= (rng << 13);
        rng ^= (rng >>> 17);
        rng ^= (rng << 5);
        return (rng & 0xffffff) / 16777216.0f;
    }

    private static int bayerQ(int x, int y) {
        return BAYER4[y & 3][x & 3] * (ONE / 16) + ONE / 32;
    }

    private static float bayer(int x, int y) {
        return (BAYER4[y & 3][x & 3] + 0.5f) / 16.0f;
    }

    private int powQ(short[] lut, int a) {
        int idx = (int) (((long) a * ((POW_LUT_N * 65536) / POW_LUT_MAX_Q)) >> 16);
        if (idx < 0) idx = 0;
        if (idx > POW_LUT_N) idx = POW_LUT_N;
        return lut[idx];
    }

    private int sqrtQ(int x) {
        int idx = x >> 2;
        if (idx < 0) idx = 0;
        if (idx > SQRT_LUT_N) idx = SQRT_LUT_N;
        return sqrtLut[idx];
    }

    private static int hash16(int x, int y) {
        int h = x * 374761393 + y * 668265263;
        h = (h ^ (h >>> 13)) * 1274126177;
        return (h ^ (h >>> 16)) & 0xffff;
    }

    private void px(int x, int y, int c) {
        if (x >= 0 && x < W && y >= 0 && y < H) {
            fb[y * W + x] = (byte) c;
        }
    }

    private int getPx(int x, int y) {
        if (x >= 0 && x < W && y >= 0 && y < H) {
            return fb[y * W + x] & 0xff;
        }
        return C_BG;
    }

    private void stamp(String[] rows, int nrows, int x0, int y0, int fill, int alt, int offset) {
        for (int r = 0; r < nrows; r++) {
            String row = rows[r + offset];
            for (int c = 0; c < row.length(); c++) {
                char ch = row.charAt(c);
                if (ch == '#') px(x0 + c, y0 + r, fill);
                else if (ch == 'o') px(x0 + c, y0 + r, alt);
            }
        }
    }

    private static void hexToRgb(int hex, float[] out) {
        out[0] = (hex >> 16) & 255;
        out[1] = (hex >> 8) & 255;
        out[2] = hex & 255;
    }

    private static int toGreenArgb(float r, float g, float b, boolean isBg, float dimScale) {
        if (isBg) return 0xFF000000;
        float lum = (r * 0.2126f + g * 0.7152f + b * 0.0722f) / 255.0f;
        // Boost midtones slightly for crisp green waveguide readability
        lum = clampf((float) Math.pow(lum, 0.85) * dimScale, 0f, 1f);
        int rr = Math.round(24f * lum);
        int gg = Math.round(255f * lum);
        int bb = Math.round(68f * lum);
        return (0xFF << 24) | (rr << 16) | (gg << 8) | bb;
    }

    private void updatePalette(int mode, float dt) {
        int m = Math.max(0, Math.min(SCHEMES_F.length - 1, mode));
        float[][] tgt = new float[5][3];
        for (int i = 0; i < 4; i++) hexToRgb(SCHEMES_F[m][i], tgt[i]);
        hexToRgb(SCHEMES_ACC[m], tgt[4]);

        float k = schemeInit ? (float) (1.0 - Math.exp(-dt * 7.0)) : 1.0f;
        for (int i = 0; i < 5; i++) {
            for (int c = 0; c < 3; c++) {
                scheme[i][c] += (tgt[i][c] - scheme[i][c]) * k;
            }
        }
        schemeInit = true;

        float[][] pal = new float[C_COUNT][3];
        for (int i = 0; i < C_COUNT; i++) hexToRgb(FIXED[i], pal[i]);
        float[] acc = scheme[4];
        System.arraycopy(scheme[0], 0, pal[C_G0], 0, 3);
        System.arraycopy(scheme[1], 0, pal[C_G1], 0, 3);
        System.arraycopy(scheme[2], 0, pal[C_G2], 0, 3);
        System.arraycopy(scheme[3], 0, pal[C_G3], 0, 3);
        System.arraycopy(acc, 0, pal[C_ACC], 0, 3);
        for (int c = 0; c < 3; c++) {
            pal[C_RIM][c] = pal[C_BL][c] + (acc[c] - pal[C_BL][c]) * 0.45f;
            pal[C_AURA1][c] = acc[c] * 0.18f;
            pal[C_AURA2][c] = acc[c] * 0.38f;
            pal[C_SPK][c] = acc[c] + (255f - acc[c]) * 0.45f;
        }

        for (int i = 0; i < C_COUNT; i++) {
            boolean bg = (i == C_BG);
            // Keep eyes/mouth dark against bright green face so expressions pop cleanly on monochrome!
            if (i == C_IRIS || i == C_MOUTH || i == C_OUT) {
                palArgb[i] = 0xFF001406;
                palDimArgb[i] = 0xFF000C04;
            } else if (i == C_SHINE || i == C_WHITE) {
                palArgb[i] = 0xFF28FF60;
                palDimArgb[i] = 0xFF18CC48;
            } else {
                palArgb[i] = toGreenArgb(pal[i][0], pal[i][1], pal[i][2], bg, 1.0f);
                palDimArgb[i] = toGreenArgb(pal[i][0], pal[i][1], pal[i][2], bg, 0.70f);
            }
        }
    }

    private float eyesUpdate(int mode, float t, float modeT, float dt) {
        if (t >= nextBlink) {
            blinkStart = t;
            nextBlink = t + (frand() < 0.2f ? 0.28f : 2.2f + frand() * 3.0f);
        }
        if (t >= nextGaze) {
            nextGaze = t + 1.2f + frand() * 2.4f;
            if (frand() < 0.35f) {
                tgx = 0;
                tgy = 0;
            } else {
                tgx = frand() * 2f - 1f;
                tgy = (frand() * 2f - 1f) * 0.6f;
            }
        }
        float gxTarget = tgx, gyTarget = tgy;
        if (mode == MODE_LISTENING) {
            gxTarget = 0f;
            gyTarget = 0.1f;
        } else if (mode == MODE_THINKING) {
            gxTarget = (float) (0.75 * Math.sin(modeT * 1.3) + 0.25);
            gyTarget = -0.85f;
        } else if (mode == MODE_SPEAKING) {
            gxTarget *= 0.3f;
            gyTarget = 0f;
        }
        float k = (float) (1.0 - Math.exp(-dt * 14.0));
        gx += (gxTarget - gx) * k;
        gy += (gyTarget - gy) * k;

        float bt = (t - blinkStart) / 0.16f;
        if (bt < 0f || bt > 1f) return 0f;
        return 1.0f - Math.abs(bt * 2f - 1f);
    }

    private void drawAura(float cx, float cy, float radius, float strength) {
        int x0 = (int) (cx - radius - 1), x1 = (int) (cx + radius + 1);
        int y0 = (int) (cy - radius - 1), y1 = (int) (cy + radius + 1);
        int cx16 = (int) (cx * 16), r2 = Math.max(1, (int) (radius * radius * 256));
        int toIdx = (SQRT_LUT_N * 65536) / r2;
        int str = qf(strength);
        for (int y = y0; y <= y1; y++) {
            int dy = (int) ((y + 0.5f - cy) * 1.1f * 16);
            int dy2 = dy * dy;
            if (dy2 >= r2) continue;
            for (int x = x0; x <= x1; x++) {
                int dx = x * 16 + 8 - cx16;
                int d2 = dx * dx + dy2;
                if (d2 >= r2) continue;
                int si = (int) (((long) d2 * toIdx) >> 16);
                if (si < 0) si = 0;
                if (si > SQRT_LUT_N) si = SQRT_LUT_N;
                int intensity = ((ONE - sqrtLut[si]) * str) >> Q;
                int b = bayerQ(x, y);
                if (intensity > qf(0.55f) + ((b * qf(0.35f)) >> Q)) {
                    px(x, y, C_AURA2);
                } else if (intensity > ((b * qf(0.9f)) >> Q)) {
                    px(x, y, C_AURA1);
                }
            }
        }
    }

    private void drawRings(float cx, float cy, float t, float level, float speed) {
        for (int k = 0; k < 2; k++) {
            float ph = fracf(t * speed + k * 0.5f);
            float r = 20f + ph * 11f;
            float fade = (1f - ph) * (0.35f + level);
            int n = (int) (r * 2.2f);
            for (int i = 0; i < n; i++) {
                float a = i * TAU / n;
                int x = iround(cx + (float) Math.cos(a) * r);
                int y = iround(cy + (float) Math.sin(a) * r * 0.92f);
                int cur = getPx(x, y);
                if (cur == C_BG || cur == C_AURA1) {
                    if (bayer(x, y) < fade) {
                        px(x, y, fade > 0.6f ? C_ACC : C_AURA2);
                    }
                }
            }
        }
    }

    private void drawShadow(float cx, float y, float halfW) {
        for (int row = 0; row < 3; row++) {
            float hw = halfW * (row == 1 ? 1.0f : 0.72f);
            for (int x = iround(cx - hw); x <= iround(cx + hw); x++) {
                float edge = Math.abs(x + 0.5f - cx) / Math.max(1f, hw);
                if (bayer(x, (int) y + row) > edge * 0.8f) {
                    px(x, (int) y + row, C_SHADOW);
                }
            }
        }
    }

    private void rowSetup(float y) {
        float v = (y - jCy) / jB;
        float a = jA * (1f + 0.07f * clampf(v, -1f, 1f));
        rowV = qf(v);
        rowInvA = qf(1.0f / a);
        rowLut = v < 0 ? powDome : powBase;
        rowBody = Math.abs(rowV) <= POW_LUT_MAX_Q;
        rowVPow = rowBody ? powQ(rowLut, Math.abs(rowV)) : 0;
        float fv = clampf((y - jFy) / jFb, -8f, 8f);
        rowFv = qf(fv);
        rowFv4 = qf(Math.min(fv * fv * fv * fv, 16f));
    }

    private int bodyField(int dx) {
        int u = (int) (((long) dx * rowInvA) >> Q);
        scUx = u;
        if (!rowBody || Math.abs(u) > POW_LUT_MAX_Q) return 2 * ONE;
        return powQ(rowLut, Math.abs(u)) + rowVPow;
    }

    private int fur(int nx, int ny, int x, int y, int ox, int oy) {
        int r2 = (int) (((long) nx * nx + (long) ny * ny) >> Q);
        int nz = r2 >= ONE ? 0 : sqrtQ(ONE - r2);
        int l = (int) (((long) (-qf(0.40f)) * nx - (long) qf(0.50f) * ny + (long) qf(0.76f) * nz) >> Q);
        int b = bayerQ(x, y);
        int rx = x - ox, ry = y - oy;
        int streak = (hash16(rx, (ry + (rx & 1) * 2) / 3) >> 4) - ONE / 2;
        int lv = l + (((b - ONE / 2) * qf(0.2f)) >> Q) + ((streak * qf(0.22f)) >> Q);
        if (r2 > qf(0.86f)
                && (((long) nx * qf(0.6f) + (long) ny * qf(0.8f)) >> Q) > qf(0.72f)
                && b < qf(0.4f)) {
            return C_RIM;
        }
        return lv > qf(0.95f) ? C_BH : lv > qf(0.62f) ? C_BL : lv > qf(0.28f) ? C_BM : C_BD;
    }

    private static void setupLimbQ(
            float x, float y, float ang, float rx, float ry,
            int[] qx, int[] qy, int[] qc, int[] qs, int[] qInvRx, int[] qInvRy, int[] qr, int i) {
        qx[i] = qf(x);
        qy[i] = qf(y);
        qc[i] = qf((float) Math.cos(ang));
        qs[i] = qf((float) Math.sin(ang));
        qInvRx[i] = qf(1.0f / rx);
        qInvRy[i] = qf(1.0f / ry);
        qr[i] = qf(Math.max(rx, ry));
    }

    private boolean inLimb(
            int[] qx, int[] qy, int[] qc, int[] qs, int[] qInvRx, int[] qInvRy, int[] qr,
            int i, int x, int y) {
        int dx = x - qx[i], dy = y - qy[i];
        if (Math.abs(dx) > qr[i] || Math.abs(dy) > qr[i]) return false;
        int u = (int) ((((long) ((dx * qc[i]) >> Q) + ((dy * qs[i]) >> Q)) * qInvRx[i]) >> Q);
        int v = (int) ((((long) ((dy * qc[i]) >> Q) - ((dx * qs[i]) >> Q)) * qInvRy[i]) >> Q);
        scLx = u;
        scLy = v;
        return (long) u * u + (long) v * v <= (long) ONE * ONE;
    }

    private void drawBodyAndLimbs() {
        Arrays.fill(mask, (byte) M_NONE);
        for (int i = 0; i < 2; i++) {
            setupLimbQ(armX[i], armY[i], armAng[i], 2.9f, 5.2f, armQx, armQy, armQc, armQs, armQinvRx, armQinvRy, armQr, i);
            setupLimbQ(footX[i], footY[i], footAng[i], 4.4f, 2.6f, footQx, footQy, footQc, footQs, footQinvRx, footQinvRy, footQr, i);
        }

        int x0 = Math.max(0, (int) (jCx - jA * 1.1f - 8));
        int x1 = Math.min(W - 1, (int) (jCx + jA * 1.1f + 8));
        int y0 = Math.max(0, (int) (jCy - jB - 8));
        int y1 = Math.min(H - 1, (int) (jCy + jB + 5));
        int ox = iround(jCx), oy = iround(jCy);
        int cx = qf(jCx), fcx = qf(jFx), invFa = qf(1.0f / jFa);

        for (int y = y0; y <= y1; y++) {
            rowSetup(y + 0.5f);
            int fy = y * ONE + ONE / 2;
            for (int x = x0; x <= x1; x++) {
                int fx = x * ONE + ONE / 2;

                boolean hitArm = false;
                for (int a = 0; a < 2 && !hitArm; a++) {
                    if (inLimb(armQx, armQy, armQc, armQs, armQinvRx, armQinvRy, armQr, a, fx, fy)) {
                        mask[y * W + x] = M_ARM;
                        int nx = ((scLx * qf(0.85f)) >> Q) + (a != 0 ? qf(0.25f) : -qf(0.25f));
                        px(x, y, fur(nx, (scLy * qf(0.8f)) >> Q, x, y, ox, oy));
                        hitArm = true;
                    }
                }
                if (hitArm) continue;

                int uy = rowV;
                int v = bodyField(fx - cx);
                int tuft = ((hash16(x - ox, y - oy) - 32768) * qf(0.16f)) >> 16;
                if (v <= ONE + tuft) {
                    int fu = (int) (((long) (fx - fcx) * invFa) >> Q);
                    fu = Math.max(-3 * ONE, Math.min(3 * ONE, fu));
                    int fu2 = (int) (((long) fu * fu) >> Q);
                    int ff = (int) (((long) fu2 * fu2) >> Q) + rowFv4;
                    int b = bayerQ(x, y);
                    if (ff <= ONE) {
                        mask[y * W + x] = M_FACE;
                        int fv = rowFv, fv1 = fv + qf(0.15f);
                        int c = C_SKIN;
                        if (fv < -qf(0.55f) && b < (((-fv - qf(0.45f)) * qf(1.8f)) >> Q)) {
                            c = C_SKIND;
                        } else if (((fu2 * qf(1.4f)) >> Q) + (((long) fv1 * fv1) >> Q) < qf(0.32f)
                                && b < qf(0.55f)) {
                            c = C_SKINL;
                        } else if (fv > qf(0.75f) && b < qf(0.4f)) {
                            c = C_SKIND;
                        }
                        px(x, y, c);
                    } else {
                        mask[y * W + x] = M_BODY;
                        if (ff < qf(1.75f)
                                && (ff < qf(1.3f) || b < (((qf(1.75f) - ff) * qf(1.4f)) >> Q))) {
                            px(x, y, ff < qf(1.3f) ? C_OUT2 : C_BD);
                        } else {
                            px(x, y, fur((scUx * qf(0.95f)) >> Q, (uy * qf(0.95f)) >> Q, x, y, ox, oy));
                        }
                    }
                    continue;
                }

                for (int f = 0; f < 2; f++) {
                    if (inLimb(footQx, footQy, footQc, footQs, footQinvRx, footQinvRy, footQr, f, fx, fy)) {
                        mask[y * W + x] = M_FOOT;
                        px(x, y, scLy < -qf(0.2f) ? C_BM : C_BD);
                        break;
                    }
                }
            }
        }

        int[][] n4 = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        for (int y = 0; y < H; y++) {
            for (int x = 0; x < W; x++) {
                int m = mask[y * W + x];
                if (m == M_NONE || m == M_FACE) continue;
                for (int[] d : n4) {
                    int xx = x + d[0], yy = y + d[1];
                    int n = (xx >= 0 && xx < W && yy >= 0 && yy < H) ? mask[yy * W + xx] : M_NONE;
                    if (n == M_NONE
                            || (m == M_ARM && (n == M_BODY || n == M_FACE))
                            || (m == M_BODY && n == M_FOOT)) {
                        px(x, y, C_OUT);
                        break;
                    }
                }
            }
        }
    }

    private void drawEye(float ex, float ey, float openness, int style) {
        int cx = iround(ex + gx * 0.8f), cy = iround(ey + gy * 0.7f);
        if (style == EYES_HAPPY) {
            stamp(STAMP_HAPPY, 2, iround(ex) - 2, iround(ey), C_IRIS, C_IRIS, 0);
            return;
        }
        if (style == EYES_X) {
            stamp(STAMP_X, 4, iround(ex) - 2, iround(ey) - 1, C_IRIS, C_IRIS, 0);
            return;
        }
        if (openness < 0.3f) {
            stamp(STAMP_SHUT, 2, iround(ex) - 2, iround(ey) + 1, C_IRIS, C_IRIS, 0);
            return;
        }
        String[] rows = (style == EYES_WIDE) ? STAMP_BIG : STAMP_BEAD;
        int n = (style == EYES_WIDE) ? 5 : 4;
        int skip = iround((1f - openness) * (n - 1));
        stamp(rows, n - skip, cx - 2, cy - 2 + skip, C_IRIS, skip != 0 ? C_IRIS : C_SHINE, skip);
    }

    private void drawBlush(int x, int y, float strength) {
        for (int j = 0; j < 3; j++) {
            for (int i = 0; i < 4; i++) {
                if (STAMP_CHEEK[j].charAt(i) != '#') continue;
                float b = bayer(x + i, y + j);
                if (b < strength) {
                    px(x - 2 + i, y + j, (j == 1 && b < strength * 0.5f) ? C_BLUSHD : C_BLUSH);
                }
            }
        }
    }

    private void drawMouth(int x, int y, int m, float open) {
        switch (m) {
            case MOUTH_SMILE:
                stamp(STAMP_SMILE, 2, x - 2, y, C_MOUTH, C_MOUTH, 0);
                break;
            case MOUTH_O:
                stamp(STAMP_O, 3, x - 2, y - 1, C_MOUTH, C_TONGUE, 0);
                break;
            case MOUTH_HMM:
                stamp(STAMP_HMM, 2, x - 1, y, C_MOUTH, C_MOUTH, 0);
                break;
            case MOUTH_TALK:
                int h = 1 + iround(clampf(open, 0f, 1f) * 3.0f);
                int w = h > 2 ? 4 : 3;
                for (int j = 0; j < h; j++) {
                    int inset = (j == 0 || j == h - 1) && h > 2 ? 1 : 0;
                    for (int i = inset; i < w - inset; i++) {
                        boolean tongue = h >= 3 && j == h - 2 && i > inset && i < w - inset - 1;
                        px(x - (w / 2) + i, y + j, tongue ? C_TONGUE : C_MOUTH);
                    }
                }
                break;
            case MOUTH_GRIN:
                stamp(STAMP_GRIN, 3, x - 2, y, C_MOUTH, C_TONGUE, 0);
                break;
            case MOUTH_FLAT:
                stamp(STAMP_FLAT, 1, x - 1, y + 1, C_MOUTH, C_MOUTH, 0);
                break;
            default:
                break;
        }
    }

    private void drawSparkle(int x, int y, float twinkle, boolean front) {
        int arm = front ? C_ACC : C_AURA2;
        int core = front ? C_WHITE : C_SPK;
        if (twinkle > 0.8f) {
            px(x, y, core);
            for (int k = 1; k <= 2; k++) {
                int c = k == 1 ? (front ? C_SPK : arm) : arm;
                px(x + k, y, c);
                px(x - k, y, c);
                px(x, y + k, c);
                px(x, y - k, c);
            }
        } else if (twinkle > 0.45f) {
            px(x, y, front ? C_SPK : arm);
            px(x + 1, y, arm);
            px(x - 1, y, arm);
            px(x, y + 1, arm);
            px(x, y - 1, arm);
        } else if (twinkle > 0.15f) {
            px(x, y, arm);
        }
    }

    private void drawSparkles(float t, float cx, float cy, boolean front, float speed, int count) {
        for (int i = 0; i < count; i++) {
            float a = t * speed + i * TAU / Math.max(1, count);
            float s = (float) Math.sin(a);
            if ((s > 0f) != front) continue;
            float rr = 25.0f + 2.0f * (float) Math.sin(i * 1.9 + t * 0.7);
            int x = iround(cx + (float) Math.cos(a) * rr);
            int y = iround(cy - 3f + s * rr * 0.42f);
            float tw = 0.5f + 0.5f * (float) Math.sin(t * 5.0 + i * 1.7);
            drawSparkle(x, y, tw, front);
        }
    }

    private void drawWaves(float cx, float cy, float bodyRx, float level, float t) {
        int n = Math.min(3, 1 + (int) (clampf(level, 0f, 1f) * 3.2f));
        for (int k = 0; k < n; k++) {
            float r = bodyRx + 5.0f + k * 3.0f;
            int span = 2 + k;
            float flick = 0.5f + 0.5f * (float) Math.sin(t * 12.0 - k * 1.4);
            for (int side = -1; side <= 1; side += 2) {
                for (int j = -span; j <= span; j++) {
                    float xo = r - (j * j) / (2.0f * r) * 3.0f;
                    int x = iround(cx + side * xo);
                    int y = iround(cy - 2f + j);
                    if (k == 0 || bayer(x, y) < 0.35f + flick * 0.65f) {
                        px(x, y, k == 0 ? C_ACC : (k == 1 ? C_G1 : C_G2));
                    }
                }
            }
        }
    }

    private void drawThoughtDots(float x, float y, float t) {
        int active = (int) (fracf(t * 1.6f) * 3.0f);
        for (int i = 0; i < 3; i++) {
            int bx = iround(x + i * 4);
            int by = iround(y - i * 3) - (i == active ? 1 : 0);
            int c = i == active ? C_G0 : C_ACC;
            px(bx, by, c);
            px(bx + 1, by, c);
            px(bx, by + 1, c);
            px(bx + 1, by + 1, i == active ? C_G1 : C_G2);
        }
    }

    private void drawHearts(float cx, float top, float t, float amount) {
        for (int i = 0; i < 2; i++) {
            float ph = fracf(t * 0.9f + i * 0.5f);
            if (ph > amount) continue;
            int hx = iround(cx + (i != 0 ? 13 : -18) + (float) Math.sin(ph * TAU + i) * 2f);
            int hy = iround(top - ph * 10f);
            stamp(STAMP_HEART, 5, hx, hy, C_HEART, C_WHITE, 0);
        }
    }

    private void drawAlert(int x, int y) {
        stamp(STAMP_BANG, 6, x - 2, y, C_ACC, C_ACC, 0);
    }

    void render(int mode, float t, float modeT, float level, float happy) {
        float dt = lastT > 0f ? clampf(t - lastT, 0f, 0.2f) : 0.04f;
        lastT = t;
        level = clampf(level, 0f, 1f);
        happy = clampf(happy, 0f, 1f);
        float fade = mode == MODE_OFF ? clampf(1.0f - modeT / 1.3f, 0f, 1f) : 1.0f;

        updatePalette(mode, dt);
        float blink = eyesUpdate(mode, t, modeT, dt);
        Arrays.fill(fb, (byte) C_BG);

        float bob, lean = 0f, hop = 0f;
        switch (mode) {
            case MODE_LISTENING:
                bob = (float) Math.sin(t * 3.0) * 0.6f;
                break;
            case MODE_THINKING:
                bob = (float) Math.sin(t * 2.4) * 0.8f;
                lean = (float) Math.sin(t * 1.3) * 1.2f;
                break;
            case MODE_SPEAKING:
                bob = (float) Math.sin(t * 5.0) * 0.6f - level * 1.5f;
                break;
            case MODE_ERROR:
                bob = 1.0f;
                lean = modeT < 0.6f ? (float) Math.sin(t * 18.0) : 0f;
                break;
            default:
                bob = (float) Math.sin(t * 1.8) * 1.0f;
                break;
        }
        if (happy > 0f) hop = (float) Math.abs(Math.sin(t * 9.0)) * 3.0f * happy;

        float boot = mode == MODE_BOOT ? clampf(modeT / 1.4f, 0f, 1f) : 1.0f;
        float pop = mode == MODE_BOOT ? clampf(modeT / 0.6f, 0f, 1f) : 1.0f;
        float squash = 1.0f - (1.0f - pop) * 0.35f + (float) Math.sin(pop * 3.1416) * 0.06f;
        float breathe = (float) Math.sin(t * 2.0 + 1.0) * 0.03f;

        jA = 16.0f * (1f + breathe) * (2.0f - squash) + level * 0.8f;
        jB = 23.0f * (1f - breathe) * squash;
        jCx = 32.0f + lean;
        jCy = 56.5f - jB + bob * 0.5f - hop;
        jFa = jA * 0.66f;
        jFb = 7.4f * squash;
        jFx = jCx + lean * 0.3f;
        jFy = jCy - jB * 0.30f + bob * 0.3f;

        float auraR = 29.0f + level * 4.0f + (float) Math.sin(t * 1.5);
        float auraS = (0.75f * boot + level * 0.4f) * fade;
        drawAura(jCx, jCy - 3f, auraR, auraS);
        if (mode == MODE_LISTENING) drawRings(jCx, jFy + 2f, t, level, 0.9f);
        else if (mode == MODE_SPEAKING) drawRings(jCx, jFy + 2f, t, level, 0.6f);
        drawShadow(jCx, 58.5f, 13.0f - hop * 0.8f);

        float spkSpeed = mode == MODE_THINKING ? 2.8f
                : mode == MODE_LISTENING ? 1.2f
                : mode == MODE_SPEAKING ? 1.5f : 0.6f;
        int spkCount = mode == MODE_BOOT ? (int) (boot * 6) : (int) (6 * fade);
        drawSparkles(t, jCx, jCy, false, spkSpeed, spkCount);

        float base = jCy + jB;
        float step = mode == MODE_SPEAKING ? (float) Math.sin(t * 5.0) * 0.6f : 0f;
        footX[0] = jCx - 7.0f; footY[0] = base - 0.5f + (happy > 0f ? hop * 0.3f : step); footAng[0] = -0.15f;
        footX[1] = jCx + 7.0f; footY[1] = base - 0.5f + (happy > 0f ? hop * 0.3f : -step); footAng[1] = 0.15f;

        float adx = jA + 0.3f, ay = jCy + 4.0f;
        switch (mode) {
            case MODE_LISTENING:
                armX[0] = jCx - adx + 1.0f; armY[0] = jFy + 5.0f; armAng[0] = 0.55f;
                armX[1] = jCx + adx - 1.0f; armY[1] = jFy + 5.0f; armAng[1] = -0.55f;
                break;
            case MODE_THINKING:
                armX[0] = jCx - adx; armY[0] = ay; armAng[0] = -0.35f;
                armX[1] = jCx + 7.5f; armY[1] = jFy + jFb + 3.5f; armAng[1] = -1.1f;
                break;
            case MODE_OFF: {
                float w = (float) Math.sin(t * 12.0) * 0.35f * fade;
                armX[0] = jCx - adx; armY[0] = ay; armAng[0] = -0.3f;
                armX[1] = jCx + adx + 1.0f; armY[1] = jCy - 4.0f; armAng[1] = -2.3f - w;
                break;
            }
            case MODE_SPEAKING: {
                float w = (float) Math.sin(t * 7.0) * (0.25f + level * 0.45f);
                armX[0] = jCx - adx; armY[0] = ay - 1.0f; armAng[0] = -0.4f - w;
                armX[1] = jCx + adx; armY[1] = ay - 1.0f; armAng[1] = 0.4f - w;
                break;
            }
            default: {
                float sway = (float) Math.sin(t * 1.8 + 0.6) * 0.08f;
                if (happy > 0f) {
                    float wig = (float) Math.sin(t * 14.0) * 0.25f;
                    armX[0] = jCx - adx - 1.0f; armY[0] = jCy - 4.0f; armAng[0] = 2.4f + wig;
                    armX[1] = jCx + adx + 1.0f; armY[1] = jCy - 4.0f; armAng[1] = -2.4f - wig;
                } else {
                    armX[0] = jCx - adx; armY[0] = ay; armAng[0] = -0.3f + sway;
                    armX[1] = jCx + adx; armY[1] = ay; armAng[1] = 0.3f - sway;
                }
                break;
            }
        }
        drawBodyAndLimbs();

        float eyeY = jFy - 0.5f;
        float eyeDx = jFa * 0.48f;
        int style = EYES_NORMAL;
        float open = 1.0f - blink;
        int mouth = MOUTH_SMILE;
        float mouthOpen = 0f;

        switch (mode) {
            case MODE_BOOT:
                open = modeT < 0.9f ? 0f : clampf((modeT - 0.9f) / 0.3f, 0f, 1f);
                break;
            case MODE_LISTENING:
                style = EYES_WIDE;
                mouth = MOUTH_O;
                break;
            case MODE_THINKING:
                open *= 0.85f;
                mouth = MOUTH_HMM;
                break;
            case MODE_SPEAKING:
                mouth = MOUTH_TALK;
                mouthOpen = level * 1.3f + 0.12f * (0.5f + 0.5f * (float) Math.sin(t * 22.0));
                break;
            case MODE_ERROR:
                style = EYES_X;
                mouth = MOUTH_FLAT;
                break;
            case MODE_OFF:
                open = clampf((1.0f - modeT) * 1.5f, 0f, 1f);
                break;
            default:
                break;
        }
        if (happy > 0.2f && mode != MODE_ERROR) {
            style = EYES_HAPPY;
            mouth = MOUTH_GRIN;
        }

        drawEye(jFx - eyeDx, eyeY, open, style);
        drawEye(jFx + eyeDx, eyeY, open, style);

        int bl = iround(jFx - eyeDx), br = iround(jFx + eyeDx), by = iround(eyeY) - 4;
        if (mode == MODE_THINKING) {
            px(bl - 1, by + 1, C_BROW); px(bl, by + 1, C_BROW);
            px(br - 1, by, C_BROW); px(br, by - 1, C_BROW);
        } else if (mode == MODE_LISTENING) {
            px(bl - 1, by - 1, C_BROW); px(bl, by - 1, C_BROW);
            px(br - 1, by - 1, C_BROW); px(br, by - 1, C_BROW);
        }

        float blush = 0.55f + happy * 0.45f + (mode == MODE_SPEAKING ? 0.15f : 0f);
        drawBlush(iround(jFx - jFa * 0.72f), iround(eyeY + 2f), blush);
        drawBlush(iround(jFx + jFa * 0.72f), iround(eyeY + 2f), blush);
        drawMouth(iround(jFx), iround(eyeY + 3f), mouth, mouthOpen);
        drawSparkles(t, jCx, jCy, true, spkSpeed, spkCount);

        float top = jCy - jB;
        if (mode == MODE_LISTENING || mode == MODE_SPEAKING) {
            drawWaves(jCx, jFy + 2f, jA, level, t);
        }
        if (mode == MODE_THINKING) {
            drawThoughtDots(jCx + 14f, top + 2f, t);
        }
        if (happy > 0f) {
            drawHearts(jCx, top + 1f, t, happy);
        }
        if (mode == MODE_ERROR) {
            drawAlert(iround(jCx + 18f), iround(top - 1f));
        }

        // Write 64x64 pixel-art into crisp integer-scaled dot-matrix Bitmap
        int s = outSize;
        for (int y = 0; y < s; y++) {
            int sy = (y * H) / s;
            boolean yEdge = s >= 192 && (((y + 1) * H) / s != sy);
            int rowOff = sy * W;
            int outOff = y * s;
            for (int x = 0; x < s; x++) {
                int sx = (x * W) / s;
                boolean edge = yEdge || (s >= 192 && (((x + 1) * W) / s != sx));
                int c = fb[rowOff + sx] & 0xff;
                pixels[outOff + x] = (edge ? palDimArgb : palArgb)[c];
            }
        }
        bitmap.setPixels(pixels, 0, s, 0, 0, s, s);
    }
}
