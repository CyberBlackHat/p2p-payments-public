# Database design

PostgreSQL stores the entire settlement state. Flyway creates and versions the schema. The diagram shows key columns and relationships. All timestamps use `TIMESTAMPTZ`, identifiers use `UUID`, and amounts use `BIGINT` agorot. The API derives the only supported currency, `ILS`.

```mermaid
erDiagram
    USER_ACCOUNTS {
        uuid id PK
        text phone UK
        text display_name
        text password_hash
        timestamptz created_at
    }
    PHONE_VERIFICATION_CHALLENGES {
        uuid id PK
        text phone
        text display_name
        text password_hash
        bytea code_hash
        integer attempts
        timestamptz created_at
        timestamptz expires_at
        timestamptz consumed_at
        uuid activated_user_id FK
    }
    AUTH_SESSIONS {
        bytea token_hash PK
        uuid user_id FK
        timestamptz created_at
        timestamptz expires_at
        timestamptz revoked_at
    }
    SECURITY_RATE_LIMITS {
        text bucket_key PK
        integer hits
        timestamptz window_expires_at
    }
    WALLETS {
        uuid id PK
        uuid user_id FK, UK
        bigint balance_minor
        timestamptz created_at
    }
    PAYMENT_REQUESTS {
        uuid id PK
        uuid requester_id FK
        uuid payer_id FK
        bigint amount_minor
        text status
        timestamptz created_at
        timestamptz decided_at
    }
    LEDGER_MOVEMENTS {
        uuid id PK
        uuid debit_wallet_id FK
        uuid credit_wallet_id FK
        bigint amount_minor
        text movement_type
        uuid payment_request_id FK, UK
        timestamptz posted_at
    }
    IDEMPOTENCY_RECORDS {
        uuid actor_id PK, FK
        text operation PK
        text idempotency_key PK
        text input_fingerprint
        integer response_status
        text response_body
        timestamptz created_at
    }

    USER_ACCOUNTS |o..o{ PHONE_VERIFICATION_CHALLENGES : activates
    USER_ACCOUNTS ||..o{ AUTH_SESSIONS : owns
    USER_ACCOUNTS |o..o| WALLETS : owns
    USER_ACCOUNTS ||..o{ PAYMENT_REQUESTS : requests
    USER_ACCOUNTS ||..o{ PAYMENT_REQUESTS : pays
    USER_ACCOUNTS ||--o{ IDEMPOTENCY_RECORDS : issues
    WALLETS ||..o{ LEDGER_MOVEMENTS : debits
    WALLETS ||..o{ LEDGER_MOVEMENTS : credits
    PAYMENT_REQUESTS |o..o| LEDGER_MOVEMENTS : settles
```

## Constraints and access paths

| Area | Rule and access path |
|---|---|
| Identity | A unique canonical phone on `user_accounts` supports exact lookup. A challenge stands independently until activation. The account, wallet, and any opening credit are created in a single transaction. A session is looked up by its token hash. Expiry indexes support cleanup of challenges, sessions, and rate-limit buckets. |
| Wallet | Unique `user_id` supports direct balance lookup and permits at most one wallet per user. Every user wallet is nonnegative and capped at `9007199254740991` agorot. The migration seeds one issuance wallet at zero. Its fixed ID and `NULL` user ID distinguish it from user wallets, and its balance can only be zero or negative. |
| Ledger | Each movement records one positive amount and two distinct wallet IDs, making its debit and credit equal. A partial unique index permits one opening credit per receiving wallet. A unique `payment_request_id` permits one settlement per request, and the reference is required precisely for `REQUEST_SETTLEMENT` movements. Opening credits debit the issuance wallet. A statement trigger rejects `UPDATE`, `DELETE`, and `TRUNCATE` on the ledger. History reads two bounded index ranges ordered by `(posted_at, id)` and merges them. The leading index columns are `debit_wallet_id` and `credit_wallet_id`, respectively. |
| Requests | Requester and payer are distinct accounts. Amounts range from 1 to `100000000` agorot. The decision timestamp is required once the request reaches `ACCEPTED` or `REJECTED` and is empty while it is `PENDING`. Indexes beginning with the requester or payer ID support listing by `(created_at, id)`. |
| Idempotency | The composite primary key `(actor_id, operation, idempotency_key)` serializes concurrent repeats. The fingerprint binds the key to validated input. The response status and body are written together in the transaction that executes the command. The database only accepts response statuses in the `200`–`499` range. |

The migrations are the source of truth for column definitions, constraints, and index names. [Identity and security migration](../src/main/resources/db/migration/V1__identity_and_security.sql), [Wallets and payments migration](../src/main/resources/db/migration/V2__wallets_and_payments.sql)

## Balance reconciliation

Each wallet starts at zero before ledger entries. The system issuance wallet records the opposite side of every opening credit, keeping every movement balanced. This read-only query returns any wallet whose materialized balance differs from its postings. On a healthy database it returns zero rows.

```sql
WITH postings AS (
    SELECT debit_wallet_id AS wallet_id, -amount_minor::numeric AS delta
    FROM ledger_movements
    UNION ALL
    SELECT credit_wallet_id AS wallet_id, amount_minor::numeric AS delta
    FROM ledger_movements
), totals AS (
    SELECT wallet_id, sum(delta) AS ledger_balance_minor
    FROM postings
    GROUP BY wallet_id
)
SELECT wallet.id, wallet.balance_minor, coalesce(totals.ledger_balance_minor, 0) AS ledger_balance_minor
FROM wallets AS wallet
LEFT JOIN totals ON totals.wallet_id = wallet.id
WHERE wallet.balance_minor <> coalesce(totals.ledger_balance_minor, 0);
```

Run it as a point-in-time read and investigate discrepancies using the ledger before attempting repairs. At scale, schedule reconciliation against consistent, resource-budgeted snapshots and alert on differences.
