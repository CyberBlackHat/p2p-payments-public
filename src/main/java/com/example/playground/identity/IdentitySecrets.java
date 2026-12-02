package com.example.playground.identity;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

@Component
class IdentitySecrets {
    private static final Pattern BEARER_TOKEN = Pattern.compile("[A-Za-z0-9_-]{43}");
    private final SecureRandom random = new SecureRandom();
    private final byte[] verificationKey;
    private final boolean demo;

    IdentitySecrets(Environment environment, @Value("${payments.demo.verification-secret:}") String secret) {
        demo = environment.matchesProfiles("demo");
        verificationKey = demo ? verificationKey(secret) : null;
    }

    boolean demoVerificationEnabled() {
        return demo;
    }

    String newVerificationCode() {
        return String.format(Locale.ROOT, "%08d", random.nextInt(100_000_000));
    }

    byte[] verificationHash(UUID challengeId, String code) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(verificationKey, "HmacSHA256"));
            return mac.doFinal((challengeId + ":" + code).getBytes(StandardCharsets.US_ASCII));
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Cannot hash a verification code", failure);
        }
    }

    String newSessionToken() {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes());
    }

    static boolean validSessionToken(String token) {
        return BEARER_TOKEN.matcher(token).matches();
    }

    static byte[] digest(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Cannot hash an identity credential", failure);
        }
    }

    private byte[] verificationKey(String secret) {
        if (secret.isBlank()) {
            return randomBytes();
        }
        byte[] configured = Base64.getUrlDecoder().decode(secret);
        if (configured.length < 32) {
            throw new IllegalArgumentException("The demo verification secret must encode at least 32 bytes.");
        }
        return configured;
    }

    private byte[] randomBytes() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return bytes;
    }
}
