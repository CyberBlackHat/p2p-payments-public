package com.example.playground.identity;

import com.example.playground.api.ApiException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.HexFormat;
import java.util.UUID;

@Component
public class IdentityRateLimiter {
    private final JdbcClient jdbc;

    IdentityRateLimiter(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void checkRecipientResolution(UUID actor) {
        check("recipient-resolution", actor.toString(), 30, Duration.ofMinutes(1));
    }

    void check(String scope, String identifier, int limit, Duration window) {
        String key = HexFormat.of().formatHex(IdentitySecrets.digest(scope + ":" + identifier));
        int hits = jdbc.sql("""
                INSERT INTO security_rate_limits (bucket_key, window_expires_at, hits)
                VALUES (:key, statement_timestamp() + make_interval(secs => :seconds), 1)
                ON CONFLICT (bucket_key) DO UPDATE SET
                    window_expires_at = CASE
                        WHEN security_rate_limits.window_expires_at <= statement_timestamp()
                        THEN EXCLUDED.window_expires_at ELSE security_rate_limits.window_expires_at END,
                    hits = CASE
                        WHEN security_rate_limits.window_expires_at <= statement_timestamp()
                        THEN 1 ELSE LEAST(security_rate_limits.hits, :limit) + 1 END
                RETURNING hits
                """)
                .param("key", key)
                .param("seconds", window.toSeconds())
                .param("limit", limit)
                .query(Integer.class)
                .single();
        if (hits > limit) {
            throw new ApiException(429, "RATE_LIMITED", "Too many attempts. Try again later.");
        }
    }
}
