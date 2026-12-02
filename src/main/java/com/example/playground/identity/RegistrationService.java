package com.example.playground.identity;

import com.example.playground.api.ApiException;
import com.example.playground.payments.WalletFundingService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.regex.Pattern;

@Service
class RegistrationService {
    private static final int ATTEMPT_LIMIT = 5;
    private static final Pattern VERIFICATION_CODE = Pattern.compile("[0-9]{8}");

    private final JdbcClient jdbc;
    private final IdentitySecrets secrets;
    private final PasswordEncoder passwords;
    private final WalletFundingService walletFunding;

    RegistrationService(JdbcClient jdbc, IdentitySecrets secrets, PasswordEncoder passwords,
                        WalletFundingService walletFunding) {
        this.jdbc = jdbc;
        this.secrets = secrets;
        this.passwords = passwords;
        this.walletFunding = walletFunding;
    }

    void requireVerificationDelivery() {
        if (!secrets.demoVerificationEnabled()) {
            throw new ApiException(503, "VERIFICATION_UNAVAILABLE", "Phone verification is unavailable.");
        }
    }

    RegistrationChallenge register(String phone, String displayName, String password) {
        String name = displayName == null ? "" : displayName.strip();
        if (name.isBlank() || name.codePointCount(0, name.length()) > 80
                || name.codePoints().anyMatch(Character::isISOControl)
                || !StandardCharsets.UTF_8.newEncoder().canEncode(name)) {
            throw new ApiException(400, "INVALID_DISPLAY_NAME", "Provide a display name of 1 to 80 characters.");
        }
        if (!acceptablePassword(password) || password.codePointCount(0, password.length()) < 12) {
            throw new ApiException(400, "INVALID_PASSWORD", "Use at least 12 characters and at most 72 UTF-8 bytes.");
        }

        UUID id = UUID.randomUUID();
        String code = secrets.newVerificationCode();
        Instant expiresAt = jdbc.sql("""
                INSERT INTO phone_verification_challenges
                    (id, phone, display_name, password_hash, code_hash, created_at, expires_at)
                VALUES (:id, :phone, :name, :password, :code, statement_timestamp(),
                        statement_timestamp() + INTERVAL '10 minutes')
                RETURNING expires_at
                """)
                .param("id", id)
                .param("phone", phone)
                .param("name", name)
                .param("password", passwords.encode(password))
                .param("code", secrets.verificationHash(id, code))
                .query((rs, row) -> rs.getObject("expires_at", OffsetDateTime.class).toInstant())
                .single();
        return new RegistrationChallenge(id, expiresAt, code);
    }

    @Transactional
    public VerificationResult verify(UUID challengeId, String code) {
        if (challengeId == null || code == null || !VERIFICATION_CODE.matcher(code).matches()) {
            return invalidVerification();
        }
        Challenge challenge = jdbc.sql("""
                SELECT phone, display_name, password_hash, code_hash, expires_at,
                       attempts, consumed_at, activated_user_id
                FROM phone_verification_challenges
                WHERE id = :id
                FOR UPDATE
                """)
                .param("id", challengeId)
                .query((rs, row) -> new Challenge(
                        rs.getString("phone"), rs.getString("display_name"), rs.getString("password_hash"),
                        rs.getBytes("code_hash"), rs.getObject("expires_at", OffsetDateTime.class).toInstant(),
                        rs.getInt("attempts"), rs.getObject("consumed_at", OffsetDateTime.class) != null,
                        rs.getObject("activated_user_id", UUID.class)))
                .optional()
                .orElse(null);
        if (challenge == null || !challenge.expiresAt().isAfter(Instant.now())
                || challenge.attempts() >= ATTEMPT_LIMIT) {
            return invalidVerification();
        }
        if (!MessageDigest.isEqual(challenge.codeHash(), secrets.verificationHash(challengeId, code))) {
            // Return the error to the controller after this transaction commits the attempt.
            jdbc.sql("UPDATE phone_verification_challenges SET attempts = attempts + 1 WHERE id = :id")
                    .param("id", challengeId)
                    .update();
            return invalidVerification();
        }
        if (challenge.consumed()) {
            return profileFor(challenge, challenge.activatedUserId());
        }

        UUID userId = UUID.randomUUID();
        int inserted = jdbc.sql("""
                INSERT INTO user_accounts (id, phone, display_name, password_hash, created_at)
                VALUES (:id, :phone, :name, :password, statement_timestamp())
                ON CONFLICT (phone) DO NOTHING
                """)
                .param("id", userId)
                .param("phone", challenge.phone())
                .param("name", challenge.displayName())
                .param("password", challenge.passwordHash())
                .update();

        UUID activatedUserId = null;
        if (inserted == 1) {
            walletFunding.openWallet(userId);
            activatedUserId = userId;
        }
        jdbc.sql("""
                UPDATE phone_verification_challenges
                SET consumed_at = statement_timestamp(), activated_user_id = :userId
                WHERE id = :id
                """)
                .param("id", challengeId)
                .param("userId", activatedUserId, Types.OTHER)
                .update();
        return profileFor(challenge, activatedUserId);
    }

    static boolean acceptablePassword(String password) {
        return password != null && password.length() <= 72 && !password.isBlank()
                && password.indexOf('\0') == -1
                && StandardCharsets.UTF_8.newEncoder().canEncode(password)
                && password.getBytes(StandardCharsets.UTF_8).length <= 72;
    }

    private VerificationResult profileFor(Challenge challenge, UUID userId) {
        if (userId == null) {
            return new VerificationResult(null,
                    new ApiException(409, "PHONE_ALREADY_REGISTERED", "This verified phone already has an account."));
        }
        return new VerificationResult(new AccountProfile(userId, challenge.phone(), challenge.displayName()), null);
    }

    private VerificationResult invalidVerification() {
        return new VerificationResult(null,
                new ApiException(400, "INVALID_VERIFICATION", "The verification challenge or code is invalid or expired."));
    }

    record RegistrationChallenge(UUID challengeId, Instant expiresAt, String developmentCode) {
    }

    record VerificationResult(AccountProfile profile, ApiException failure) {
        AccountProfile resolve() {
            if (failure != null) {
                throw failure;
            }
            return profile;
        }
    }

    private record Challenge(String phone, String displayName, String passwordHash, byte[] codeHash,
                             Instant expiresAt, int attempts, boolean consumed, UUID activatedUserId) {
    }
}
