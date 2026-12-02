package com.example.playground.payments;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

final class PaymentViews {
    static final String CURRENCY = "ILS";

    private PaymentViews() {
    }

    record Wallet(UUID id, long balanceMinor, String currency) {
    }

    record Party(UUID userId, String displayName) {
    }

    record Movement(UUID id, long amountMinor, String currency, Instant postedAt, String type,
                    String status, String direction, Party counterparty, UUID paymentRequestId) {
    }

    record Request(UUID id, Party requester, Party payer, long amountMinor, String currency,
                   String status, Instant createdAt, Instant decidedAt, UUID transferId) {
    }

    record Page<T>(List<T> items, String nextCursor) {
    }
}
