package com.example.playground.payments;

/** A deterministic outcome raised before any financial writes. */
final class PaymentRejection extends RuntimeException {
    private final int status;
    private final String code;

    PaymentRejection(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    int status() {
        return status;
    }

    String code() {
        return code;
    }
}
