package com.ensure.proxy.auth;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.security.*;
import java.util.*;

public record PasswordHash(String algorithm, int iterations, String salt, String derived) {
    private static final String ALGORITHM = "PBKDF2WithHmacSHA256";
    private static final int ITERATIONS = 600_000;
    private static final SecureRandom RANDOM = new SecureRandom();

    public PasswordHash {
        if (!ALGORITHM.equals(algorithm) || iterations < ITERATIONS || iterations > 2_000_000
                || decode(salt).length != 16 || decode(derived).length != 32) {
            throw new IllegalArgumentException("账户密码参数无效");
        }
    }

    private static byte[] decode(String value) {
        return Base64.getDecoder().decode(value);
    }

    public static PasswordHash create(char[] password) {
        if (password.length < 12 || password.length > 128) throw new IllegalArgumentException("密码长度需为 12 至 128");
        byte[] salt = new byte[16];
        RANDOM.nextBytes(salt);
        var encoder = Base64.getEncoder();
        return new PasswordHash(ALGORITHM, ITERATIONS, encoder.encodeToString(salt),
                encoder.encodeToString(derive(password, salt, ITERATIONS)));
    }

    boolean matches(char[] password) {
        byte[] actual = derive(password, decode(salt), iterations);
        try {
            return MessageDigest.isEqual(decode(derived), actual);
        } finally {
            Arrays.fill(actual, (byte) 0);
        }
    }

    private static byte[] derive(char[] password, byte[] salt, int iterations) {
        var spec = new PBEKeySpec(password, salt, iterations, 256);
        try {
            return SecretKeyFactory.getInstance(ALGORITHM).generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException unavailable) {
            throw new IllegalStateException("密码验证不可用");
        } finally {
            spec.clearPassword();
        }
    }

    @Override public String toString() { return "PasswordHash[redacted]"; }
}
