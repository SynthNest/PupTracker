package com.puptracker.app.sync;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Cryptography for local Wi-Fi pairing and sync. Plain Java (no Android APIs) so it is unit
 * tested on the JVM.
 *
 * <ul>
 *   <li>Pairing code: 12 characters from a 32-symbol alphabet (60 bits), single use, short lived.</li>
 *   <li>Pairing key: PBKDF2-HMAC-SHA256(code, host nonce, 120 000 iterations). Implemented here
 *       because "PBKDF2WithHmacSHA256" is missing from SecretKeyFactory before Android 8.</li>
 *   <li>Messages: AES-256-GCM with a random 96-bit IV and the handshake nonce as associated data.</li>
 *   <li>After pairing, both phones share a random 256-bit key that never leaves them.</li>
 * </ul>
 */
public final class SyncCrypto {
    public static final int KEY_BYTES = 32;
    public static final int NONCE_BYTES = 16;
    public static final int IV_BYTES = 12;
    public static final int TAG_BITS = 128;
    public static final int PBKDF2_ITERATIONS = 120_000;
    public static final int CODE_LENGTH = 12;
    /** No 0/O or 1/I to avoid misreading. */
    public static final String CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    private SyncCrypto() {}

    public static String newPairingCode(SecureRandom random) {
        StringBuilder sb = new StringBuilder(CODE_LENGTH);
        for (int i = 0; i < CODE_LENGTH; i++) sb.append(CODE_ALPHABET.charAt(random.nextInt(CODE_ALPHABET.length())));
        return sb.toString();
    }

    /** "abcd-efgh-jklm" → "ABCDEFGHJKLM", or null if it is not a well-formed code. */
    public static String normalizeCode(String input) {
        if (input == null) return null;
        StringBuilder sb = new StringBuilder();
        for (char c : input.toUpperCase(java.util.Locale.ROOT).toCharArray()) {
            if (c == '-' || c == ' ') continue;
            if (CODE_ALPHABET.indexOf(c) < 0) return null;
            sb.append(c);
        }
        return sb.length() == CODE_LENGTH ? sb.toString() : null;
    }

    public static String formatCode(String code) {
        return code.substring(0, 4) + "-" + code.substring(4, 8) + "-" + code.substring(8);
    }

    public static byte[] randomBytes(SecureRandom random, int n) {
        byte[] b = new byte[n];
        random.nextBytes(b);
        return b;
    }

    /** PBKDF2-HMAC-SHA256 producing a 256-bit key. */
    public static byte[] deriveKey(String code, byte[] salt, int iterations) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(code.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] u = new byte[salt.length + 4];
        System.arraycopy(salt, 0, u, 0, salt.length);
        u[salt.length + 3] = 1; // block index 1 (one 32-byte block is all we need)
        u = mac.doFinal(u);
        byte[] out = u.clone();
        for (int i = 1; i < iterations; i++) {
            u = mac.doFinal(u);
            for (int j = 0; j < out.length; j++) out[j] ^= u[j];
        }
        return out;
    }

    public static byte[] encrypt(byte[] key, byte[] plaintext, byte[] aad, SecureRandom random) throws GeneralSecurityException {
        byte[] iv = randomBytes(random, IV_BYTES);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, iv));
        c.updateAAD(aad);
        byte[] ct = c.doFinal(plaintext);
        byte[] out = new byte[IV_BYTES + ct.length];
        System.arraycopy(iv, 0, out, 0, IV_BYTES);
        System.arraycopy(ct, 0, out, IV_BYTES, ct.length);
        return out;
    }

    /** Throws if the key is wrong or anything was tampered with. */
    public static byte[] decrypt(byte[] key, byte[] blob, byte[] aad) throws GeneralSecurityException {
        if (blob == null || blob.length < IV_BYTES + TAG_BITS / 8) throw new GeneralSecurityException("short message");
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, blob, 0, IV_BYTES));
        c.updateAAD(aad);
        return c.doFinal(blob, IV_BYTES, blob.length - IV_BYTES);
    }

    /** Short, non-reversible label used to find the partner on the network without revealing anything. */
    public static String fingerprint(byte[] key) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update("puptracker-discovery-v1".getBytes(StandardCharsets.UTF_8));
            byte[] d = md.digest(key);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 6; i++) sb.append(String.format("%02x", d[i]));
            return sb.toString();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public static void wipe(byte[] b) { if (b != null) Arrays.fill(b, (byte) 0); }
}
