package com.cayleywcs.auth;

import org.springframework.stereotype.Service;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

@Service
public class PasswordService {
    private static final String BCRYPT_PREFIX = "{bcrypt}";
    private static final BCryptPasswordEncoder BCRYPT = new BCryptPasswordEncoder(12);

    public static String encodeNew(String password) {
        if (password.isBlank() || password.codePointCount(0, password.length()) < 12
                || password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new IllegalArgumentException("Administrator password requires at least 12 characters and at most 72 UTF-8 bytes");
        }
        return BCRYPT_PREFIX + BCRYPT.encode(password);
    }

    public boolean matches(String submittedPassword, String storedHash) {
        if (submittedPassword == null || storedHash == null) {
            return false;
        }
        if (storedHash.startsWith(BCRYPT_PREFIX)) {
            return submittedPassword.getBytes(StandardCharsets.UTF_8).length <= 72
                    && BCRYPT.matches(submittedPassword, storedHash.substring(BCRYPT_PREFIX.length()));
        }
        return storedHash.equalsIgnoreCase(submittedPassword)
                || storedHash.equalsIgnoreCase(md5Hex(submittedPassword));
    }

    public String md5Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("MD5");
            byte[] bytes = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder builder = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                builder.append(String.format("%02x", b));
            }
            return builder.toString();
        } catch (Exception ex) {
            throw new IllegalStateException("MD5 is not available", ex);
        }
    }
}
