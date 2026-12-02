package com.example.playground.payments;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;

@Service
class PaymentCommands {
    static final long MAX_PAYMENT_MINOR = 100_000_000;
    static final long MAX_BALANCE_MINOR = 9_007_199_254_740_991L;

    private final JdbcTemplate jdbc;
    private final PaymentQueries queries;

    PaymentCommands(JdbcTemplate jdbc, PaymentQueries queries) {
        this.jdbc = jdbc;
        this.queries = queries;
    }

    PaymentViews.Movement transfer(UUID actor, String recipientPhone, long amount) {
        UUID recipient = otherUser(actor, recipientPhone);
        var wallets = lockWallets(actor, recipient, amount);
        UUID transferId = post(wallets, amount, "DIRECT_TRANSFER", null);
        return queries.postedTransfer(wallets.debit().id(), transferId);
    }

    PaymentViews.Request requestMoney(UUID actor, String payerPhone, long amount) {
        UUID payer = otherUser(actor, payerPhone);
        UUID requestId = UUID.randomUUID();
        int created = jdbc.update("""
                INSERT INTO payment_requests (id, requester_id, payer_id, amount_minor, status, created_at)
                VALUES (?, ?, ?, ?, 'PENDING', clock_timestamp())
                """, requestId, actor, payer, amount);
        requireSingleWrite(created, "Payment request creation");
        return queries.writtenRequest(actor, requestId);
    }

    PaymentViews.Request decideRequest(UUID payer, UUID requestId, Decision decision) {
        var request = jdbc.query("""
                SELECT requester_id, amount_minor, status FROM payment_requests
                WHERE id = ? AND payer_id = ?
                FOR NO KEY UPDATE
                """, (rs, row) -> new LockedRequest(rs.getObject("requester_id", UUID.class),
                rs.getLong("amount_minor"), rs.getString("status")), requestId, payer)
                .stream().findFirst().orElseThrow(() ->
                        new PaymentRejection(404, "PAYMENT_REQUEST_NOT_FOUND", "Payment request was not found."));
        if (!"PENDING".equals(request.status())) {
            throw new PaymentRejection(409, "PAYMENT_REQUEST_ALREADY_DECIDED", "Payment request was already decided.");
        }

        if (decision == Decision.ACCEPTED) {
            var wallets = lockWallets(payer, request.requester(), request.amount());
            post(wallets, request.amount(), "REQUEST_SETTLEMENT", requestId);
        }
        int decided = jdbc.update("""
                UPDATE payment_requests SET status = ?, decided_at = clock_timestamp() WHERE id = ?
                """, decision.name(), requestId);
        requireSingleWrite(decided, "Payment request decision");
        return queries.writtenRequest(payer, requestId);
    }

    private UUID otherUser(UUID actor, String phone) {
        var userId = jdbc.query("SELECT id FROM user_accounts WHERE phone = ?",
                        (rs, row) -> rs.getObject("id", UUID.class), phone)
                .stream().findFirst().orElseThrow(() ->
                        new PaymentRejection(404, "USER_NOT_FOUND", "User was not found."));
        if (userId.equals(actor)) {
            throw new PaymentRejection(400, "SELF_PAYMENT", "Both sides of a payment must be different users.");
        }
        return userId;
    }

    private WalletPair lockWallets(UUID payer, UUID recipient, long amount) {
        List<LockedWallet> locked = jdbc.query("""
                SELECT id, user_id, balance_minor FROM wallets
                WHERE user_id IN (?, ?)
                ORDER BY id FOR NO KEY UPDATE
                """, (rs, row) -> new LockedWallet(rs.getObject("id", UUID.class),
                rs.getObject("user_id", UUID.class), rs.getLong("balance_minor")), payer, recipient);
        if (locked.size() != 2) {
            throw new IllegalStateException("Both participants must have wallets");
        }

        var first = locked.get(0);
        var second = locked.get(1);
        var wallets = first.userId().equals(payer) ? new WalletPair(first, second) : new WalletPair(second, first);
        if (wallets.debit().balance() < amount) {
            throw new PaymentRejection(409, "INSUFFICIENT_FUNDS", "The payer has insufficient funds.");
        }
        if (wallets.credit().balance() > MAX_BALANCE_MINOR - amount) {
            throw new PaymentRejection(409, "WALLET_LIMIT_EXCEEDED", "The recipient wallet would exceed its balance limit.");
        }
        return wallets;
    }

    private UUID post(WalletPair wallets, long amount, String type, UUID requestId) {
        var sender = wallets.debit();
        var recipient = wallets.credit();
        int debited = jdbc.update("UPDATE wallets SET balance_minor = ? WHERE id = ?",
                sender.balance() - amount, sender.id());
        requireSingleWrite(debited, "Wallet debit");
        int credited = jdbc.update("UPDATE wallets SET balance_minor = ? WHERE id = ?",
                recipient.balance() + amount, recipient.id());
        requireSingleWrite(credited, "Wallet credit");
        UUID movementId = UUID.randomUUID();
        int posted = jdbc.update("""
                INSERT INTO ledger_movements
                  (id, debit_wallet_id, credit_wallet_id, amount_minor, movement_type, payment_request_id, posted_at)
                VALUES (?, ?, ?, ?, ?, ?, clock_timestamp())
                """, movementId, sender.id(), recipient.id(), amount, type, requestId);
        requireSingleWrite(posted, "Ledger posting");
        return movementId;
    }

    static void requireSingleWrite(int affected, String operation) {
        if (affected != 1) {
            throw new IllegalStateException(operation + " did not affect exactly one row");
        }
    }

    enum Decision { ACCEPTED, REJECTED }

    private record LockedWallet(UUID id, UUID userId, long balance) {
    }

    private record WalletPair(LockedWallet debit, LockedWallet credit) {
    }

    private record LockedRequest(UUID requester, long amount, String status) {
    }
}
