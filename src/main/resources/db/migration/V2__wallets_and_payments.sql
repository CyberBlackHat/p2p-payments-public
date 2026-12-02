CREATE TABLE wallets (
    id uuid PRIMARY KEY,
    user_id uuid UNIQUE REFERENCES user_accounts (id),
    balance_minor bigint NOT NULL,
    created_at timestamptz NOT NULL,
    CHECK (
        (user_id IS NULL AND id = '00000000-0000-0000-0000-000000000001' AND balance_minor <= 0)
        OR (user_id IS NOT NULL AND id <> '00000000-0000-0000-0000-000000000001'
            AND balance_minor BETWEEN 0 AND 9007199254740991)
    )
);

INSERT INTO wallets (id, user_id, balance_minor, created_at)
VALUES ('00000000-0000-0000-0000-000000000001', NULL, 0, CURRENT_TIMESTAMP);

CREATE TABLE payment_requests (
    id uuid PRIMARY KEY,
    requester_id uuid NOT NULL REFERENCES user_accounts (id),
    payer_id uuid NOT NULL REFERENCES user_accounts (id),
    amount_minor bigint NOT NULL CHECK (amount_minor BETWEEN 1 AND 100000000),
    status text NOT NULL CHECK (status IN ('PENDING', 'ACCEPTED', 'REJECTED')),
    created_at timestamptz NOT NULL,
    decided_at timestamptz,
    CHECK (requester_id <> payer_id),
    CHECK ((status = 'PENDING') = (decided_at IS NULL))
);

CREATE INDEX payment_requests_requester_history_idx ON payment_requests (requester_id, created_at DESC, id DESC);
CREATE INDEX payment_requests_payer_history_idx ON payment_requests (payer_id, created_at DESC, id DESC);

CREATE TABLE ledger_movements (
    id uuid PRIMARY KEY,
    debit_wallet_id uuid NOT NULL REFERENCES wallets (id),
    credit_wallet_id uuid NOT NULL REFERENCES wallets (id),
    amount_minor bigint NOT NULL CHECK (amount_minor > 0),
    movement_type text NOT NULL CHECK (movement_type IN ('OPENING_CREDIT', 'DIRECT_TRANSFER', 'REQUEST_SETTLEMENT')),
    payment_request_id uuid UNIQUE REFERENCES payment_requests (id),
    posted_at timestamptz NOT NULL,
    CHECK (debit_wallet_id <> credit_wallet_id),
    CHECK ((movement_type = 'REQUEST_SETTLEMENT') = (payment_request_id IS NOT NULL)),
    CHECK ((movement_type = 'OPENING_CREDIT') = (debit_wallet_id = '00000000-0000-0000-0000-000000000001')),
    CHECK (credit_wallet_id <> '00000000-0000-0000-0000-000000000001'),
    CHECK (amount_minor <= CASE WHEN movement_type = 'OPENING_CREDIT' THEN 9007199254740991 ELSE 100000000 END)
);

CREATE INDEX ledger_movements_debit_history_idx ON ledger_movements (debit_wallet_id, posted_at DESC, id DESC);
CREATE INDEX ledger_movements_credit_history_idx ON ledger_movements (credit_wallet_id, posted_at DESC, id DESC);
CREATE UNIQUE INDEX ledger_movements_single_opening_idx ON ledger_movements (credit_wallet_id)
WHERE movement_type = 'OPENING_CREDIT';

CREATE FUNCTION protect_ledger_movements() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Ledger movements are append-only';
END;
$$;

CREATE TRIGGER ledger_movements_append_only
BEFORE UPDATE OR DELETE OR TRUNCATE ON ledger_movements
FOR EACH STATEMENT EXECUTE FUNCTION protect_ledger_movements();

CREATE TABLE idempotency_records (
    actor_id uuid NOT NULL REFERENCES user_accounts (id),
    operation text NOT NULL,
    idempotency_key text NOT NULL CHECK (char_length(idempotency_key) BETWEEN 1 AND 128),
    input_fingerprint text NOT NULL,
    response_status integer,
    response_body text,
    created_at timestamptz NOT NULL,
    PRIMARY KEY (actor_id, operation, idempotency_key),
    CHECK ((response_status IS NULL) = (response_body IS NULL)),
    CHECK (response_status BETWEEN 200 AND 499)
);
