package com.example.playground.payments;

import com.example.playground.api.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;

@Service
class IdempotencyService {
    private static final Pattern VALID_KEY = Pattern.compile("[A-Za-z0-9._~-]{1,128}");

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final TransactionTemplate transactions;

    IdempotencyService(JdbcTemplate jdbc, ObjectMapper json, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.json = json;
        transactions = new TransactionTemplate(transactionManager);
        transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    Response execute(UUID actor, Operation operation, String key, String input, Supplier<?> command) {
        if (key == null || !VALID_KEY.matcher(key).matches()) {
            throw new ApiException(400, "INVALID_IDEMPOTENCY_KEY", "Provide a valid Idempotency-Key header.");
        }

        String fingerprint = fingerprint(input);
        Response response = transactions.execute(transaction -> saveOrReplay(actor, operation, key, fingerprint, command));
        if (response.status() >= 400) {
            var failure = json.readValue(response.body(), Failure.class);
            throw new ApiException(response.status(), failure.code(), failure.message());
        }
        return response;
    }

    String resourceId(Response response) {
        return json.readTree(response.body()).required("id").stringValue();
    }

    private Response saveOrReplay(UUID actor, Operation operation, String key, String fingerprint, Supplier<?> command) {
        int claimed = jdbc.update("""
                INSERT INTO idempotency_records (actor_id, operation, idempotency_key, input_fingerprint, created_at)
                VALUES (?, ?, ?, ?, clock_timestamp())
                ON CONFLICT (actor_id, operation, idempotency_key) DO NOTHING
                """, actor, operation.name(), key, fingerprint);
        if (claimed == 0) {
            // READ COMMITTED gives this next statement visibility into the winning transaction.
            var saved = jdbc.queryForObject("""
                    SELECT input_fingerprint, response_status, response_body
                    FROM idempotency_records
                    WHERE actor_id = ? AND operation = ? AND idempotency_key = ?
                    """, (rs, row) -> new Saved(rs.getString("input_fingerprint"),
                    new Response(rs.getInt("response_status"), rs.getString("response_body"))),
                    actor, operation.name(), key);
            if (!fingerprint.equals(saved.fingerprint())) {
                throw new ApiException(409, "IDEMPOTENCY_CONFLICT", "The key was already used with different input.");
            }
            return saved.response();
        }

        Response outcome;
        try {
            outcome = new Response(operation.successStatus, json.writeValueAsString(command.get()));
        } catch (PaymentRejection rejection) {
            // A business rejection occurs before financial writes, so only the outcome is committed.
            var failure = new Failure(rejection.code(), rejection.getMessage());
            outcome = new Response(rejection.status(), json.writeValueAsString(failure));
        }

        int recorded = jdbc.update("""
                UPDATE idempotency_records
                SET response_status = ?, response_body = ?
                WHERE actor_id = ? AND operation = ? AND idempotency_key = ?
                """, outcome.status(), outcome.body(), actor, operation.name(), key);
        PaymentCommands.requireSingleWrite(recorded, "Idempotency outcome recording");
        return outcome;
    }

    private static String fingerprint(String input) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    enum Operation {
        DIRECT_TRANSFER(201), CREATE_PAYMENT_REQUEST(201), ACCEPT_PAYMENT_REQUEST(200), REJECT_PAYMENT_REQUEST(200);

        private final int successStatus;

        Operation(int successStatus) {
            this.successStatus = successStatus;
        }
    }

    record Response(int status, String body) {
    }

    private record Saved(String fingerprint, Response response) {
    }

    private record Failure(String code, String message) {
    }
}
