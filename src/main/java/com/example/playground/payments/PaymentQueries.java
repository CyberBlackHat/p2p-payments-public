package com.example.playground.payments;

import com.example.playground.api.ApiException;
import com.example.playground.payments.PaymentPage.Position;
import com.example.playground.payments.PaymentViews.Movement;
import com.example.playground.payments.PaymentViews.Page;
import com.example.playground.payments.PaymentViews.Party;
import com.example.playground.payments.PaymentViews.Request;
import com.example.playground.payments.PaymentViews.Wallet;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

import static com.example.playground.payments.PaymentViews.CURRENCY;

@Repository
class PaymentQueries {
    private static final String MOVEMENT_VIEW = """
            SELECT movement.id, movement.amount_minor, movement.posted_at, movement.movement_type,
                   movement.payment_request_id,
                   CASE WHEN movement.credit_wallet_id = :walletId THEN 'INCOMING' ELSE 'OUTGOING' END AS direction,
                   other_user.id AS other_id, COALESCE(other_user.display_name, 'System funding') AS other_name
            FROM %s movement
            JOIN wallets other_wallet ON other_wallet.id = CASE
                WHEN movement.credit_wallet_id = :walletId THEN movement.debit_wallet_id
                ELSE movement.credit_wallet_id END
            LEFT JOIN user_accounts other_user ON other_user.id = other_wallet.user_id
            """;

    private static final RowMapper<Movement> MOVEMENT = (rs, row) -> new Movement(
            rs.getObject("id", UUID.class), rs.getLong("amount_minor"), CURRENCY,
            rs.getObject("posted_at", OffsetDateTime.class).toInstant(), rs.getString("movement_type"),
            "COMPLETED", rs.getString("direction"),
            new Party(rs.getObject("other_id", UUID.class), rs.getString("other_name")),
            rs.getObject("payment_request_id", UUID.class));

    private static final String REQUEST_VIEW = """
            SELECT request.id, request.amount_minor, request.status, request.created_at, request.decided_at,
                   requester.id AS requester_id, requester.display_name AS requester_name,
                   payer.id AS payer_id, payer.display_name AS payer_name, movement.id AS transfer_id
            FROM %s request
            JOIN user_accounts requester ON requester.id = request.requester_id
            JOIN user_accounts payer ON payer.id = request.payer_id
            LEFT JOIN ledger_movements movement ON movement.payment_request_id = request.id
            """;

    private static final RowMapper<Request> REQUEST = (rs, row) -> {
        var decidedAt = rs.getObject("decided_at", OffsetDateTime.class);
        return new Request(rs.getObject("id", UUID.class),
                new Party(rs.getObject("requester_id", UUID.class), rs.getString("requester_name")),
                new Party(rs.getObject("payer_id", UUID.class), rs.getString("payer_name")),
                rs.getLong("amount_minor"), CURRENCY, rs.getString("status"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                decidedAt == null ? null : decidedAt.toInstant(), rs.getObject("transfer_id", UUID.class));
    };

    private final NamedParameterJdbcTemplate jdbc;

    PaymentQueries(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Wallet wallet(UUID userId) {
        return jdbc.query("""
                SELECT id, balance_minor FROM wallets WHERE user_id = :userId
                """, new MapSqlParameterSource("userId", userId), (rs, row) ->
                new Wallet(rs.getObject("id", UUID.class), rs.getLong("balance_minor"), CURRENCY))
                .stream().findFirst().orElseThrow(() ->
                        new ApiException(404, "WALLET_NOT_FOUND", "Wallet was not found."));
    }

    Movement transfer(UUID userId, UUID movementId) {
        UUID walletId = wallet(userId).id();
        return findTransfer(walletId, movementId).orElseThrow(() ->
                new ApiException(404, "TRANSFER_NOT_FOUND", "Transfer was not found."));
    }

    Movement postedTransfer(UUID walletId, UUID movementId) {
        return findTransfer(walletId, movementId).orElseThrow(() ->
                new IllegalStateException("The posted transfer could not be read"));
    }

    private Optional<Movement> findTransfer(UUID walletId, UUID movementId) {
        return jdbc.query(MOVEMENT_VIEW.formatted("ledger_movements") + """
                        WHERE movement.id = :movementId AND movement.movement_type <> 'OPENING_CREDIT'
                          AND (movement.debit_wallet_id = :walletId OR movement.credit_wallet_id = :walletId)
                        """, new MapSqlParameterSource("walletId", walletId).addValue("movementId", movementId), MOVEMENT)
                .stream().findFirst();
    }

    Request paymentRequest(UUID userId, UUID requestId) {
        return findPaymentRequest(userId, requestId).orElseThrow(() ->
                new ApiException(404, "PAYMENT_REQUEST_NOT_FOUND", "Payment request was not found."));
    }

    Request writtenRequest(UUID userId, UUID requestId) {
        return findPaymentRequest(userId, requestId).orElseThrow(() ->
                new IllegalStateException("The written payment request could not be read"));
    }

    private Optional<Request> findPaymentRequest(UUID userId, UUID requestId) {
        return jdbc.query(REQUEST_VIEW.formatted("payment_requests") + """
                        WHERE request.id = :requestId AND (request.requester_id = :userId OR request.payer_id = :userId)
                        """, new MapSqlParameterSource("userId", userId).addValue("requestId", requestId), REQUEST)
                .stream().findFirst();
    }

    Page<Movement> history(UUID userId, PaymentPage page) {
        var params = pageParams(page).addValue("walletId", wallet(userId).id());
        String source = "(" + ledgerSide("debit_wallet_id", page) + " UNION ALL "
                + ledgerSide("credit_wallet_id", page) + ")";
        var rows = jdbc.query(MOVEMENT_VIEW.formatted(source) + """
                ORDER BY movement.posted_at DESC, movement.id DESC LIMIT :fetchSize
                """, params, MOVEMENT);
        return page.finish(rows, row -> new Position(row.postedAt(), row.id()));
    }

    Page<Request> paymentRequests(UUID userId, PaymentPage page, String role, String status) {
        var params = pageParams(page).addValue("userId", userId).addValue("status", status);
        String source = switch (role) {
            case "sent" -> requestSide("requester_id", page, status);
            case "received" -> requestSide("payer_id", page, status);
            default -> requestSide("requester_id", page, status) + " UNION ALL " + requestSide("payer_id", page, status);
        };
        var rows = jdbc.query(REQUEST_VIEW.formatted("(" + source + ")") + """
                ORDER BY request.created_at DESC, request.id DESC LIMIT :fetchSize
                """, params, REQUEST);
        return page.finish(rows, row -> new Position(row.createdAt(), row.id()));
    }

    private static String ledgerSide(String column, PaymentPage page) {
        String after = page.after() == null ? "" : " AND (posted_at, id) < (:afterTime, :afterId)";
        return "(SELECT * FROM ledger_movements WHERE " + column + " = :walletId" + after
                + " ORDER BY posted_at DESC, id DESC LIMIT :fetchSize)";
    }

    private static String requestSide(String column, PaymentPage page, String status) {
        String after = page.after() == null ? "" : " AND (created_at, id) < (:afterTime, :afterId)";
        String filter = status == null ? "" : " AND status = :status";
        return "(SELECT * FROM payment_requests WHERE " + column + " = :userId" + filter + after
                + " ORDER BY created_at DESC, id DESC LIMIT :fetchSize)";
    }

    private static MapSqlParameterSource pageParams(PaymentPage page) {
        var params = new MapSqlParameterSource("fetchSize", page.fetchSize());
        if (page.after() != null) {
            params.addValue("afterTime", page.after().utcTime());
            params.addValue("afterId", page.after().id());
        }
        return params;
    }
}
