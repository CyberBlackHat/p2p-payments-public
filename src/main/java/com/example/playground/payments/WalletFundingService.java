package com.example.playground.payments;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
public class WalletFundingService {
    private static final UUID SYSTEM_WALLET_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");

    private final JdbcTemplate jdbc;
    private final long openingCredit;

    public WalletFundingService(JdbcTemplate jdbc, @Value("${payments.opening-credit-minor:100000}") long openingCredit) {
        if (openingCredit < 0 || openingCredit > PaymentCommands.MAX_BALANCE_MINOR) {
            throw new IllegalArgumentException("Opening credit is outside the supported range");
        }
        this.jdbc = jdbc;
        this.openingCredit = openingCredit;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void openWallet(UUID userId) {
        UUID walletId = UUID.randomUUID();
        int opened = jdbc.update("""
                INSERT INTO wallets (id, user_id, balance_minor, created_at)
                VALUES (?, ?, ?, clock_timestamp())
                """, walletId, userId, openingCredit);
        PaymentCommands.requireSingleWrite(opened, "Wallet creation");
        if (openingCredit == 0) {
            return;
        }

        int debited = jdbc.update("UPDATE wallets SET balance_minor = balance_minor - ? WHERE id = ?",
                openingCredit, SYSTEM_WALLET_ID);
        PaymentCommands.requireSingleWrite(debited, "System wallet debit");
        int posted = jdbc.update("""
                INSERT INTO ledger_movements
                  (id, debit_wallet_id, credit_wallet_id, amount_minor, movement_type, posted_at)
                VALUES (?, ?, ?, ?, 'OPENING_CREDIT', clock_timestamp())
                """, UUID.randomUUID(), SYSTEM_WALLET_ID, walletId, openingCredit);
        PaymentCommands.requireSingleWrite(posted, "Opening credit posting");
    }
}
