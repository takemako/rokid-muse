// Copyright (c) Meta Platforms, Inc. and affiliates.
// Adapted to Java for Android, 2026. Licensed under Apache-2.0.
package com.takemako.rokidmuse;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.bouncycastle.math.ec.rfc7748.X25519;

/** Noise_XX_25519_AESGCM_SHA256 initiator for Meta Muse cloud transport. */
final class Noise {
    static final byte[] EMPTY = new byte[0];

    static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            if (p != null && p.length > 0) {
                o.write(p, 0, p.length);
            }
        }
        return o.toByteArray();
    }

    static byte[] hash(byte[] b) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(b);
    }

    static byte[] hmac(byte[] k, byte[] b) throws Exception {
        Mac m = Mac.getInstance("HmacSHA256");
        m.init(new SecretKeySpec(k, "HmacSHA256"));
        return m.doFinal(b);
    }

    static byte[][] hkdf(byte[] k, byte[] b) throws Exception {
        byte[] t = hmac(k, b);
        byte[] a = hmac(t, new byte[] {1});
        return new byte[][] {a, hmac(t, concat(a, new byte[] {2}))};
    }

    static final class CipherState {
        byte[] key;
        long nonce;
        boolean dead;

        CipherState() {}

        CipherState(byte[] k) {
            this.key = k;
        }

        synchronized byte[] apply(boolean encrypt, byte[] ad, byte[] data) throws Exception {
            if (dead) throw new IOException("cipher poisoned");
            if (key == null) return data;
            if (nonce >= 9007199254740991L) {
                dead = true;
                throw new IOException("nonce exhausted");
            }
            byte[] iv = ByteBuffer.allocate(12).putInt(0).putLong(nonce++).array();
            try {
                Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                c.init(
                        encrypt ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE,
                        new SecretKeySpec(key, "AES"),
                        new GCMParameterSpec(128, iv));
                c.updateAAD(ad);
                return c.doFinal(data);
            } catch (Exception e) {
                dead = true;
                throw e;
            }
        }

        synchronized void destroy() {
            dead = true;
            if (key != null) {
                Arrays.fill(key, (byte) 0);
                key = null;
            }
        }
    }

    private byte[] ck, h, e, re;
    private CipherState cipher = new CipherState();
    private int phase;

    Noise() throws Exception {
        h = Arrays.copyOf("Noise_XX_25519_AESGCM_SHA256".getBytes(StandardCharsets.UTF_8), 32);
        ck = h.clone();
        mixHash(EMPTY);
    }

    private void mixHash(byte[] b) throws Exception {
        h = hash(concat(h, b));
    }

    private void mixKey(byte[] b) throws Exception {
        byte[][] k = hkdf(ck, b);
        ck = k[0];
        cipher = new CipherState(k[1]);
    }

    private byte[] enc(byte[] b) throws Exception {
        byte[] c = cipher.apply(true, h, b);
        mixHash(c);
        return c;
    }

    private byte[] dec(byte[] b) throws Exception {
        byte[] p = cipher.apply(false, h, b);
        mixHash(b);
        return p;
    }

    private static byte[] key() {
        byte[] k = new byte[32];
        new SecureRandom().nextBytes(k);
        return k;
    }

    private static byte[] pub(byte[] k) {
        byte[] p = new byte[32];
        X25519.scalarMultBase(k, 0, p, 0);
        return p;
    }

    private static byte[] dh(byte[] k, byte[] p) throws Exception {
        if (p.length != 32) throw new IOException("invalid X25519 key");
        byte[] out = new byte[32];
        if (!X25519.calculateAgreement(k, 0, p, 0, out, 0)) {
            throw new IOException("low order X25519 key");
        }
        return out;
    }

    byte[] message1() throws Exception {
        if (phase != 0) throw new IOException("handshake phase");
        e = key();
        byte[] p = pub(e);
        mixHash(p);
        enc(EMPTY);
        phase = 1;
        return p;
    }

    byte[] message2(byte[] b) throws Exception {
        if (phase != 1 || b.length < 96) throw new IOException("invalid handshake message2");
        re = Arrays.copyOfRange(b, 0, 32);
        mixHash(re);
        mixKey(dh(e, re));
        byte[] rs = dec(Arrays.copyOfRange(b, 32, 80));
        mixKey(dh(e, rs));
        byte[] payload = dec(Arrays.copyOfRange(b, 80, b.length));
        phase = 2;
        return payload;
    }

    byte[] message3() throws Exception {
        if (phase != 2) throw new IOException("handshake phase");
        byte[] s = key();
        byte[] a = enc(pub(s));
        mixKey(dh(s, re));
        byte[] b = enc(EMPTY);
        phase = 3;
        Arrays.fill(s, (byte) 0);
        return concat(a, b);
    }

    CipherState[] split() throws Exception {
        if (phase != 3) throw new IOException("handshake phase");
        byte[][] k = hkdf(ck, EMPTY);
        phase = 4;
        Arrays.fill(e, (byte) 0);
        Arrays.fill(ck, (byte) 0);
        return new CipherState[] {new CipherState(k[0]), new CipherState(k[1])};
    }
}
