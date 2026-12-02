# P2P Payments

A Java 21 and Spring Boot REST API for transferring simulated Israeli shekels between users identified by phone number. Each verified demo account starts with ILS 1,000. Users can send money, request a payment, accept or reject requests, and view their wallet and transaction history.

## Clone and run locally

Start Docker with Compose v2 and make sure port 8080 is free. The health check command requires curl 7.71 or later.

```sh
git clone https://github.com/CyberBlackHat/p2p-payments-public.git
cd p2p-payments-public
docker compose up --build -d
curl -fsS --max-time 3 --retry 20 --retry-all-errors --retry-delay 1 http://127.0.0.1:8080/actuator/health
```

The health check retries while the app starts. The API is ready when the response shows `"status":"UP"`.

Compose starts PostgreSQL 17 and the application. The database and role both default to `payments`, and the local password defaults to `payments-local`. Set `POSTGRES_PASSWORD` before the first startup to choose another local password. Flyway applies the migrations at startup. The API listens on loopback, and PostgreSQL is reachable from the application on the Compose network. `docker compose logs -f app` shows application startup and migration output. `docker compose down` stops the services and preserves the database volume.

If Compose is installed as a standalone executable, use `docker-compose` in these commands.

To run the Java process directly, use JDK 21 and create a `payments` database in a local PostgreSQL instance. The role needs permission to create and migrate the schema.

```sh
SPRING_DATASOURCE_URL='jdbc:postgresql://127.0.0.1:5432/payments' \
SPRING_DATASOURCE_USERNAME=payments \
SPRING_DATASOURCE_PASSWORD='your-local-password' \
SPRING_PROFILES_ACTIVE=demo \
SERVER_ADDRESS=127.0.0.1 \
./mvnw spring-boot:run
```

### Try a transfer and a payment request

The example uses `curl` and `jq` and registers two users in a fresh demo database. The local `demo` profile returns the verification code in the registration response for convenient testing. Keep this profile on a trusted local machine and use synthetic identities.

```sh
API=http://127.0.0.1:8080/api/v1

register_and_log_in() {
  phone=$1
  display_name=$2
  demo_password='local-demo-passphrase-2026'

  challenge=$(jq -cn --arg phone "$phone" --arg displayName "$display_name" \
    --arg password "$demo_password" '{phone: $phone, displayName: $displayName, password: $password}' |
    curl -fsS "$API/users" -H 'Content-Type: application/json' --data-binary @-) || return

  printf '%s\n' "$challenge" | jq '{challengeId, code: .developmentCode}' |
    curl -fsS "$API/users/verify-phone" -H 'Content-Type: application/json' --data-binary @- >/dev/null || return

  jq -cn --arg phone "$phone" --arg password "$demo_password" '{phone: $phone, password: $password}' |
    curl -fsS "$API/auth/sessions" -H 'Content-Type: application/json' --data-binary @- |
    jq -er '.accessToken'
}

ALICE_TOKEN=$(register_and_log_in +12025550101 Alice)
BOB_TOKEN=$(register_and_log_in +12025550102 Bob)

# Alice finds Bob and sends him ILS 100.
curl -fsS "$API/users/lookup" -H "Authorization: Bearer $ALICE_TOKEN" \
  -H 'Content-Type: application/json' --data '{"phone":"+12025550102"}' | jq
curl -fsS "$API/transfers" -H "Authorization: Bearer $ALICE_TOKEN" \
  -H 'Idempotency-Key: demo-alice-to-bob-001' -H 'Content-Type: application/json' \
  --data '{"recipientPhone":"+12025550102","amountMinor":10000}' | jq

# Alice asks Bob for ILS 200, and Bob accepts.
REQUEST_ID=$(curl -fsS "$API/payment-requests" -H "Authorization: Bearer $ALICE_TOKEN" \
  -H 'Idempotency-Key: demo-alice-request-001' -H 'Content-Type: application/json' \
  --data '{"payerPhone":"+12025550102","amountMinor":20000}' | jq -er '.id')
curl -fsS -X POST "$API/payment-requests/$REQUEST_ID/accept" \
  -H "Authorization: Bearer $BOB_TOKEN" -H 'Idempotency-Key: demo-bob-accept-001' | jq

curl -fsS "$API/me/wallet" -H "Authorization: Bearer $ALICE_TOKEN" |
  jq '{user: "Alice", balanceMinor, currency}'
curl -fsS "$API/me/wallet" -H "Authorization: Bearer $BOB_TOKEN" |
  jq '{user: "Bob", balanceMinor, currency}'
curl -fsS "$API/me/transactions?limit=20" -H "Authorization: Bearer $ALICE_TOKEN" | jq
```

With the default opening credit, Alice's wallet shows `110000` agorot (ILS 1,100) and Bob's shows `90000` agorot (ILS 900). To replay the payment commands, reuse the existing bearer tokens or log in again, skip registration, and use the same idempotency keys.

## Run the tests

```sh
./mvnw verify
```

The test suite uses Java 21 and runs payment and security integration tests against real PostgreSQL. Testcontainers needs a running Docker-compatible daemon and access to its socket. See the runtime setup instructions if the tests cannot find Docker. [Testcontainers runtime requirements](https://java.testcontainers.org/supported_docker_environment/)

On macOS with the default Colima profile and loopback port forwarding, use:

```sh
DOCKER_HOST="unix://$HOME/.colima/default/docker.sock" \
  TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock \
  TESTCONTAINERS_HOST_OVERRIDE=127.0.0.1 \
  ./mvnw verify
```

To use an existing PostgreSQL server, create a dedicated empty test database and pass its connection settings. The suite writes to the configured database, so use a database reserved for the tests.

```sh
TEST_DATABASE_URL='jdbc:postgresql://127.0.0.1:5432/payments_test' \
TEST_DATABASE_USERNAME=payments_test \
TEST_DATABASE_PASSWORD='your-test-password' \
./mvnw verify
```

## Architecture and API

- Java classes, data model, payment reliability, and scaling bottlenecks. [System design and scaling PDF](docs/p2p-payments-design.pdf)
- Versioned endpoints, request and response models, status codes, and client retry behavior. [OpenAPI contract](docs/openapi.yaml)
- Authorization, transaction boundaries, reliability, and how to evolve the service as traffic grows. [Architecture and decisions](docs/architecture.md)
- Entity diagram, integrity constraints, access paths, and a reconciliation query. [Database design](docs/database.md)

The Spring Boot API uses JDBC and PostgreSQL for identity, sessions, wallets, payment requests, and the ledger. Every posted movement updates both balances and inserts an immutable debit-credit record in one database transaction. Payment commands require an `Idempotency-Key`. After an uncertain response, resend the original command and key to recover the outcome without moving funds twice.

## Assumptions and limitations

This is an API-only implementation with simulated funds, immutable phone identities, and an ILS-only ledger. `PAYMENTS_OPENING_CREDIT_MINOR` controls the amount issued per activation. The `demo` profile returns verification codes directly to callers. Registration outside that profile requires a delivery provider. The release uses one PostgreSQL writer and depends on its availability for authentication and payments.

With additional time, priorities are real verification delivery and account recovery, production configuration and secret management, managed PostgreSQL high availability with tested restores, scheduled reconciliation, and workload testing for lock contention and history throughput. See the scale plan for the metrics that would drive those changes. [Architecture and decisions](docs/architecture.md)
