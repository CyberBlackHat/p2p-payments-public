# Architecture and decisions

```mermaid
flowchart LR
    User[REST client] --> API[Spring Boot API /api/v1]
    API --> Identity[Identity and bearer authentication]
    API --> Payments[Wallets, transfers, payment requests, history]
    Identity -->|open wallet on activation| Payments
    Identity --> DB[(PostgreSQL)]
    Payments -->|one settlement transaction| DB
    Migrations[Flyway migrations] --> DB
```

## Identity and data protection

An account binds a unique canonical E.164 phone number to a stable UUID. Before activation the applicant presents a one-time verification code. The challenge has an expiration and attempt count, and it cannot reserve a phone number. Activation creates the identity, wallet, and opening credit atomically. The `demo` profile delivers the code in the registration response for loopback development. A deployed signup flow requires a real verification delivery integration.

The API exchanges a phone and password for an expiring opaque bearer token. Spring Security hashes passwords with bcrypt at work factor 12. PostgreSQL stores token hashes, and logout revokes the current token. Clients must protect the bearer token like a password and send it in the `Authorization` header over TLS when deployed. The lookup API authenticates callers and receives the phone in the request body. It returns the matching user's ID and display name. Apply the same redaction to HTTP access logs, tracing, proxies, and exception reporting when deploying. Rate limits protect registration, verification, login, and lookup from abuse. [Spring Security password storage](https://docs.spring.io/spring-security/reference/features/authentication/password-storage.html)

Sessions expire after 12 hours. Verification challenges expire after 10 minutes, allow five incorrect attempts, and can replay a successful activation while valid. The application stores a keyed hash of the code. By default each process generates its own verification key, so restarting invalidates outstanding challenges. For local runs that need a stable key, configure `PAYMENTS_DEMO_VERIFICATION_SECRET` with at least 32 random bytes encoded in base64url.

The rate limiter uses fixed windows in PostgreSQL. Registration permits 20 attempts per connection address and five per phone per hour. Verification permits 60 attempts per address per ten minutes, in addition to the challenge limit. Login permits 30 attempts per address and ten per phone per five minutes. Exact phone lookup, transfer creation, and payment-request creation share a budget of 30 attempts per authenticated user per minute. This budget also covers missing recipients and retries. Address-based limits use the direct connection address. A deployment behind a reverse proxy needs a trusted client-address policy.

The service derives the acting user from the session. A wallet and its history belong to that user. Both parties may read a transfer or a payment request, and only the designated payer can accept or reject the request. Foreign and missing resources share a `404` response. User-visible ILS balances and movement amounts are integer agorot, with bounds that preserve JavaScript integer precision. Clients see all timestamps in UTC.

## Payment transaction

1. Validate the command and claim a key scoped by actor and operation. Compare the fingerprint of the normalized input against an existing key before replaying its outcome.
2. For a request decision, lock the request before reading its decision state. When the decision transfers money, lock both wallet rows in a stable ID order and check the payer balance under lock.
3. Write the debit and credit to the wallet balances, append one ledger movement, and update the payment request if applicable. Save the response status and body on the idempotency record in the same PostgreSQL transaction.
4. Commit before sending the HTTP response. PostgreSQL rolls back every uncommitted write on transaction failure. The ledger is the auditable record of movements, and the balance column is its transactionally maintained summary.

Wallet row locking prevents two commands from spending the same funds. A unique payment request reference on the ledger prevents duplicate settlement. The PostgreSQL `READ COMMITTED` workflow deliberately acquires its final state under row locks. Stable ordering reduces deadlock risk. [PostgreSQL transaction isolation](https://www.postgresql.org/docs/current/transaction-iso.html), [PostgreSQL explicit locking](https://www.postgresql.org/docs/current/explicit-locking.html)

## Outcomes and retries

| Situation | Outcome |
|---|---|
| The recipient is missing or the command is invalid | The API returns problem details and no movement is posted. |
| Two commands contend for the same balance | Each accepted debit uses the committed balance observed under the wallet lock. |
| The payer lacks funds when accepting a request | The API returns `409` and leaves the request pending. After the balance changes, a deliberate new attempt uses a fresh key. |
| Accept and reject race | One action decides the request. A later conflicting decision returns `409`. |
| The client times out or loses the response | Resend the same command with the original key. A committed operation replays its outcome and a rolled-back operation can be attempted safely. |
| A key is reused with different command input | The API returns `409`. |
| The shared budget for recipient resolution is exhausted | The API returns `429`. Wait for the window to reset and reuse the original key if retrying a payment. |
| A transient database failure interrupts settlement | The API returns `503` for retryable failures. PostgreSQL rolls back an uncommitted transaction. Back off and use the same key to retry or resolve an uncertain commit. |
| An unexpected error prevents completion | The API returns `500 INTERNAL_ERROR` with a generic message. Treat the outcome as uncertain and reuse the same key to check or retry. |

Keys and their recorded outcomes are retained. Replaying a previous business outcome with its key preserves that result even if conditions have since changed. A future retention policy should preserve enough durable information to detect a previously committed use of a key. Use a new key for a new payment intent.

Clients can use the problem `code` for application behavior and display `detail` for context. Examples include `INVALID_REQUEST` for malformed input, `INSUFFICIENT_FUNDS` for a spending rejection, and `IDEMPOTENCY_CONFLICT` for changed input under a previously used key. Temporary database failures return `503 SERVICE_UNAVAILABLE`. An inactive verification delivery profile uses `503 VERIFICATION_UNAVAILABLE`. [RFC 9457](https://www.rfc-editor.org/rfc/rfc9457.html), [OpenAPI error codes](openapi.yaml)

History lists posted movements, including the opening credit. Pending and rejected payment requests have their own list. Keyset pagination navigates newest-first using timestamp and ID. Clients should treat cursors as opaque and start from the first page again to refresh recent activity. Each page reflects the committed data the service can see when it serves that page.

## Scale and reliability plan

1. **Measure the existing system.** Load test send and accept with realistic distributions, including popular recipients. Track settlement latency, rejected commands, lock waits, retry outcomes, deadlocks, connection pool usage, database growth, and history query plans. Define availability, recovery time, and recovery point objectives using deployment requirements.
2. **Scale the API and harden operations.** Run stateless application replicas, cap each connection pool against the database budget, and separate migration and application roles. Add managed PostgreSQL failover, backups, point-in-time recovery, regular restore tests, audited reconciliation, and cleanup of expired sessions, verification challenges, and rate-limit buckets. Validate failover handling against lost connections at commit and retry with the same key.
3. **Scale history selectively.** Keep balance and money decisions on the primary. Use a replica or a dedicated read model for history only after defining acceptable lag and read-your-writes behavior. Measure index maintenance before partitioning large movement and idempotency tables. If notifications become a requirement, publish them through an outbox written by the settlement transaction.
4. **Address measured write contention.** Optimize lock duration and investigate contention on the system issuance account first. A heavily used wallet still requires ordered updates to its spendable balance. Consider ledger partitioning or a different write architecture only after quantifying the limits of the single-writer design and specifying how cross-partition transfers preserve atomic settlement.
