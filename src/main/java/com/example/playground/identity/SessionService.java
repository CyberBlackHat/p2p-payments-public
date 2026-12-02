package com.example.playground.identity;

import com.example.playground.api.ApiException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

@Service
class SessionService {
    private final JdbcClient jdbc;
    private final IdentitySecrets secrets;
    private final PasswordEncoder passwords;
    private final String dummyPasswordHash;

    SessionService(JdbcClient jdbc, IdentitySecrets secrets, PasswordEncoder passwords) {
        this.jdbc = jdbc;
        this.secrets = secrets;
        this.passwords = passwords;
        dummyPasswordHash = passwords.encode("timing-work-for-unknown-accounts");
    }

    LoginResponse login(String phone, String password) {
        Credentials credentials = jdbc.sql("SELECT id, password_hash FROM user_accounts WHERE phone = :phone")
                .param("phone", phone)
                .query((rs, row) -> new Credentials(rs.getObject("id", UUID.class), rs.getString("password_hash")))
                .optional()
                .orElse(null);
        String storedHash = credentials == null ? dummyPasswordHash : credentials.passwordHash();
        if (!RegistrationService.acceptablePassword(password) || !passwords.matches(password, storedHash)
                || credentials == null) {
            throw new ApiException(401, "INVALID_CREDENTIALS", "The phone number or password is invalid.");
        }

        String token = secrets.newSessionToken();
        Instant expiresAt = jdbc.sql("""
                INSERT INTO auth_sessions (token_hash, user_id, created_at, expires_at)
                VALUES (:hash, :id, statement_timestamp(), statement_timestamp() + INTERVAL '12 hours')
                RETURNING expires_at
                """)
                .param("hash", IdentitySecrets.digest(token))
                .param("id", credentials.id())
                .query((rs, row) -> rs.getObject("expires_at", OffsetDateTime.class).toInstant())
                .single();
        return new LoginResponse(token, "Bearer", expiresAt);
    }

    Optional<UUID> authenticate(byte[] tokenHash) {
        return jdbc.sql("""
                SELECT user_id FROM auth_sessions
                WHERE token_hash = :hash AND revoked_at IS NULL AND expires_at > statement_timestamp()
                """)
                .param("hash", tokenHash)
                .query(UUID.class)
                .optional();
    }

    void revoke(byte[] tokenHash) {
        jdbc.sql("""
                UPDATE auth_sessions SET revoked_at = statement_timestamp()
                WHERE token_hash = :hash AND revoked_at IS NULL
                """)
                .param("hash", tokenHash)
                .update();
    }

    AccountProfile profile(UUID userId) {
        return jdbc.sql("SELECT id, phone, display_name FROM user_accounts WHERE id = :id")
                .param("id", userId)
                .query((rs, row) -> new AccountProfile(
                        rs.getObject("id", UUID.class), rs.getString("phone"), rs.getString("display_name")))
                .optional()
                .orElseThrow(() -> new ApiException(404, "USER_NOT_FOUND", "The user could not be found."));
    }

    RecipientProfile lookup(String phone) {
        return jdbc.sql("SELECT id, display_name FROM user_accounts WHERE phone = :phone")
                .param("phone", phone)
                .query((rs, row) -> new RecipientProfile(rs.getObject("id", UUID.class), rs.getString("display_name")))
                .optional()
                .orElseThrow(() -> new ApiException(404, "USER_NOT_FOUND", "The user could not be found."));
    }

    record LoginResponse(String accessToken, String tokenType, Instant expiresAt) {
    }

    record RecipientProfile(UUID id, String displayName) {
    }

    private record Credentials(UUID id, String passwordHash) {
    }
}
