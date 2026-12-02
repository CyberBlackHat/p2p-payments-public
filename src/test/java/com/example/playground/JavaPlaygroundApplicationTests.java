package com.example.playground;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ActiveProfiles("demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class JavaPlaygroundApplicationTests {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String PASSWORD = "example-only-password";
    private static final long OPENING_BALANCE = 100_000;
    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static PostgreSQLContainer postgres;

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        String externalDatabase = System.getenv("TEST_DATABASE_URL");
        if (externalDatabase == null || externalDatabase.isBlank()) {
            postgres = new PostgreSQLContainer("postgres:17-alpine");
            postgres.start();
            properties.add("spring.datasource.url", postgres::getJdbcUrl);
            properties.add("spring.datasource.username", postgres::getUsername);
            properties.add("spring.datasource.password", postgres::getPassword);
        } else {
            properties.add("spring.datasource.url", () -> externalDatabase);
            properties.add("spring.datasource.username",
                    () -> System.getenv().getOrDefault("TEST_DATABASE_USERNAME", "payments"));
            properties.add("spring.datasource.password",
                    () -> System.getenv().getOrDefault("TEST_DATABASE_PASSWORD", "payments-local"));
        }
        properties.add("payments.opening-credit-minor", () -> OPENING_BALANCE);
    }

    @AfterAll
    static void closeClients() {
        CLIENT.close();
        if (postgres != null) {
            postgres.stop();
        }
    }

    @BeforeEach
    void resetRateLimits() {
        jdbc.update("DELETE FROM security_rate_limits");
    }

    @Test
    void verifiesPhoneOnceAndProtectsAccountAndWallet() throws Exception {
        String phone = newPhone();
        var challenge = register(phone, "Alice");
        assertProblem(call("POST", "/auth/sessions", null, null, credentials(phone)),
                401, "INVALID_CREDENTIALS");

        var verification = Map.of("challengeId", challenge.required("challengeId").stringValue(),
                "code", challenge.required("developmentCode").stringValue());
        var profile = expect(call("POST", "/users/verify-phone", null, null, verification), 201);
        var replay = expect(call("POST", "/users/verify-phone", null, null, verification), 201);
        assertEquals(profile, replay);

        var token = expect(call("POST", "/auth/sessions", null, null, credentials(phone)), 200)
                .required("accessToken").stringValue();
        var alice = new User(phone, token, profile.required("id").stringValue());
        assertEquals(profile, expect(call("GET", "/me", alice, null, null), 200));
        assertEquals(OPENING_BALANCE, balance(alice));
        var history = expect(call("GET", "/me/transactions", alice, null, null), 200).required("items");
        assertEquals(1, history.size());
        assertEquals("OPENING_CREDIT", history.get(0).required("type").stringValue());
        assertEquals("INCOMING", history.get(0).required("direction").stringValue());

        var bob = account("Bob");
        var lookup = expect(call("POST", "/users/lookup", bob, null, Map.of("phone", alice.phone())), 200);
        assertEquals(alice.id(), lookup.required("id").stringValue());
        assertFalse(lookup.has("phone"));
        assertEquals(204, call("DELETE", "/auth/sessions/current", alice, null, null).statusCode());
        assertProblem(call("GET", "/me", alice, null, null), 401, "AUTHENTICATION_REQUIRED");
    }

    @Test
    void concurrentRegistrationChallengesCanIssueOnlyOneWallet() throws Exception {
        String phone = newPhone();
        var first = verifyInput(register(phone, "Alice"));
        var second = verifyInput(register(phone, "Other applicant"));
        var results = concurrently(() -> call("POST", "/users/verify-phone", null, null, first),
                () -> call("POST", "/users/verify-phone", null, null, second));
        assertEquals(List.of(201, 409), results.stream().map(HttpResponse::statusCode).sorted().toList());
        var failure = results.stream().filter(result -> result.statusCode() == 409).findFirst().orElseThrow();
        assertProblem(failure, 409, "PHONE_ALREADY_REGISTERED");
        assertEquals(1L, jdbc.queryForObject("""
                SELECT count(*) FROM ledger_movements movement
                JOIN wallets wallet ON wallet.id = movement.credit_wallet_id
                JOIN user_accounts account ON account.id = wallet.user_id
                WHERE account.phone = ? AND movement.movement_type = 'OPENING_CREDIT'
                """, Long.class, phone));
    }

    @Test
    void rejectsInvalidAmountsAndUnknownRecipientsWithoutChangingBalances() throws Exception {
        var alice = account("Alice");
        var bob = account("Bob");
        for (Object invalid : List.of(0, -1, 1.25, "100", 100_000_001)) {
            assertProblem(call("POST", "/transfers", alice, newKey(),
                    Map.of("recipientPhone", bob.phone(), "amountMinor", invalid)), 400, "INVALID_AMOUNT");
        }
        assertProblem(transfer(alice, alice, 100, newKey()), 400, "SELF_PAYMENT");
        assertProblem(call("POST", "/transfers", alice, newKey(),
                Map.of("recipientPhone", newPhone(), "amountMinor", 100)), 404, "USER_NOT_FOUND");
        assertEquals(OPENING_BALANCE, balance(alice));
        assertEquals(OPENING_BALANCE, balance(bob));
    }

    @Test
    void rollsBackFailedTransferAndReplaysACommittedRetry() throws Exception {
        var alice = account("Alice");
        var bob = account("Bob");
        var stranger = account("Unrelated user");
        String key = newKey();

        jdbc.execute("""
                CREATE FUNCTION test_force_posting_failure() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    RAISE EXCEPTION 'intentional posting failure' USING ERRCODE = '40001';
                END;
                $$
                """);
        try {
            jdbc.execute("""
                    CREATE TRIGGER test_force_posting_failure BEFORE INSERT ON ledger_movements
                    FOR EACH ROW WHEN (NEW.movement_type = 'DIRECT_TRANSFER')
                    EXECUTE FUNCTION test_force_posting_failure()
                    """);
            assertProblem(transfer(alice, bob, 10_000, key), 503, "SERVICE_UNAVAILABLE");
            assertEquals(OPENING_BALANCE, balance(alice));
            assertEquals(OPENING_BALANCE, balance(bob));
            assertEquals(0L, jdbc.queryForObject("""
                    SELECT count(*) FROM idempotency_records WHERE actor_id = ? AND idempotency_key = ?
                    """, Long.class, UUID.fromString(alice.id()), key));
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS test_force_posting_failure ON ledger_movements");
            jdbc.execute("DROP FUNCTION test_force_posting_failure()");
        }

        var committed = transfer(alice, bob, 10_000, key);
        var movement = expect(committed, 201);
        var retry = transfer(alice, bob, 10_000, key);
        assertEquals(201, retry.statusCode());
        assertEquals(committed.body(), retry.body());
        assertEquals(committed.headers().firstValue("Location"), retry.headers().firstValue("Location"));
        assertProblem(transfer(alice, bob, 10_001, key), 409, "IDEMPOTENCY_CONFLICT");
        assertEquals(OPENING_BALANCE - 10_000, balance(alice));
        assertEquals(OPENING_BALANCE + 10_000, balance(bob));

        String address = "/transfers/" + movement.required("id").stringValue();
        assertEquals("INCOMING", expect(call("GET", address, bob, null, null), 200).required("direction").stringValue());
        assertProblem(call("GET", address, stranger, null, null), 404, "TRANSFER_NOT_FOUND");
    }

    @Test
    void preventsOverspendingUnderConcurrentTransfers() throws Exception {
        var alice = account("Alice");
        var bob = account("Bob");
        var carol = account("Carol");
        var results = concurrently(() -> transfer(alice, bob, 70_000, newKey()),
                () -> transfer(alice, carol, 70_000, newKey()));

        assertEquals(List.of(201, 409), results.stream().map(HttpResponse::statusCode).sorted().toList());
        var failure = results.stream().filter(result -> result.statusCode() == 409).findFirst().orElseThrow();
        assertProblem(failure, 409, "INSUFFICIENT_FUNDS");
        assertEquals(30_000, balance(alice));
        assertEquals(270_000, balance(bob) + balance(carol));
    }

    @Test
    void postsConcurrentSameKeyOnlyOnceAndSupportsOppositeDirectionTransfers() throws Exception {
        var alice = account("Alice");
        var bob = account("Bob");
        String key = newKey();
        var duplicates = concurrently(() -> transfer(alice, bob, 10_000, key),
                () -> transfer(alice, bob, 10_000, key));
        assertEquals(expect(duplicates.getFirst(), 201), expect(duplicates.getLast(), 201));
        assertEquals(90_000, balance(alice));
        assertEquals(110_000, balance(bob));

        var opposite = concurrently(() -> transfer(alice, bob, 5_000, newKey()),
                () -> transfer(bob, alice, 15_000, newKey()));
        assertEquals(List.of(201, 201), opposite.stream().map(HttpResponse::statusCode).toList());
        assertEquals(OPENING_BALANCE, balance(alice));
        assertEquals(OPENING_BALANCE, balance(bob));
    }

    @Test
    void permitsExactlyOneConcurrentRequestDecision() throws Exception {
        var alice = account("Alice");
        var bob = account("Bob");
        var stranger = account("Unrelated user");
        var request = newRequest(alice, bob, 20_000);
        String address = "/payment-requests/" + request.required("id").stringValue();
        var duplicateKey = newKey();
        assertProblem(call("GET", address, stranger, null, null), 404, "PAYMENT_REQUEST_NOT_FOUND");
        assertProblem(call("POST", address + "/accept", alice, newKey(), null), 404, "PAYMENT_REQUEST_NOT_FOUND");

        var results = concurrently(() -> call("POST", address + "/accept", bob, duplicateKey, null),
                () -> call("POST", address + "/reject", bob, duplicateKey, null));
        assertEquals(List.of(200, 409), results.stream().map(HttpResponse::statusCode).sorted().toList());
        var failure = results.stream().filter(result -> result.statusCode() == 409).findFirst().orElseThrow();
        assertProblem(failure, 409, "PAYMENT_REQUEST_ALREADY_DECIDED");
        var decided = expect(call("GET", address, alice, null, null), 200);
        boolean accepted = "ACCEPTED".equals(decided.required("status").stringValue());
        assertEquals(accepted ? 120_000 : OPENING_BALANCE, balance(alice));
        assertEquals(accepted ? 80_000 : OPENING_BALANCE, balance(bob));
        assertEquals(accepted, !decided.required("transferId").isNull());

        var replay = expect(call("POST", address + (accepted ? "/accept" : "/reject"), bob, duplicateKey, null), 200);
        assertEquals(decided, replay);
    }

    @Test
    void keepsInsufficientRequestPendingAndSupportsASecondAttemptAfterFunding() throws Exception {
        var alice = account("Alice");
        var bob = account("Bob");
        var carol = account("Carol");
        var request = newRequest(alice, bob, 120_000);
        String address = "/payment-requests/" + request.required("id").stringValue();
        String key = newKey();

        assertProblem(call("POST", address + "/accept", bob, key, null), 409, "INSUFFICIENT_FUNDS");
        assertEquals("PENDING", expect(call("GET", address, bob, null, null), 200).required("status").stringValue());
        expect(transfer(carol, bob, 20_000, newKey()), 201);
        assertProblem(call("POST", address + "/accept", bob, key, null), 409, "INSUFFICIENT_FUNDS");
        var accepted = expect(call("POST", address + "/accept", bob, newKey(), null), 200);
        assertEquals("ACCEPTED", accepted.required("status").stringValue());
        assertEquals(220_000, balance(alice));
        assertEquals(0, balance(bob));
    }

    @Test
    void pagesHistoryAndRequestsWithoutDuplicateItems() throws Exception {
        var alice = account("Alice");
        var bob = account("Bob");
        expect(transfer(alice, bob, 100, newKey()), 201);
        expect(transfer(bob, alice, 300, newKey()), 201);
        newRequest(alice, bob, 100);
        newRequest(alice, bob, 200);
        newRequest(bob, alice, 300);

        assertEquals(3, idsAcrossPages("/me/transactions?limit=1", alice).size());
        assertEquals(2, idsAcrossPages("/me/payment-requests?role=sent&status=PENDING&limit=1", alice).size());
        assertEquals(1, idsAcrossPages("/me/payment-requests?role=received&limit=1", alice).size());
        String cursor = expect(call("GET", "/me/transactions?limit=1", alice, null, null), 200)
                .required("nextCursor").stringValue();
        assertProblem(call("GET", "/me/transactions?cursor=" + encode(cursor), bob, null, null),
                400, "INVALID_CURSOR");
    }

    @Test
    void sharesTheRecipientResolutionRateLimitAcrossEndpoints() throws Exception {
        var alice = account("Alice");
        var bob = account("Bob");
        for (int attempts = 0; attempts < 28; attempts++) {
            expect(call("POST", "/users/lookup", alice, null, Map.of("phone", bob.phone())), 200);
        }
        newRequest(alice, bob, 100);
        String key = newKey();
        expect(transfer(alice, bob, 100, key), 201);
        assertProblem(transfer(alice, bob, 100, key), 429, "RATE_LIMITED");
        assertEquals(99_900, balance(alice));
        assertEquals(100_100, balance(bob));
    }

    private JsonNode register(String phone, String displayName) throws Exception {
        return expect(call("POST", "/users", null, null,
                Map.of("phone", phone, "displayName", displayName, "password", PASSWORD)), 202);
    }

    private User account(String displayName) throws Exception {
        String phone = newPhone();
        var challenge = register(phone, displayName);
        var profile = expect(call("POST", "/users/verify-phone", null, null, verifyInput(challenge)), 201);
        var access = expect(call("POST", "/auth/sessions", null, null, credentials(phone)), 200);
        return new User(phone, access.required("accessToken").stringValue(), profile.required("id").stringValue());
    }

    private static Map<String, String> verifyInput(JsonNode challenge) {
        return Map.of("challengeId", challenge.required("challengeId").stringValue(),
                "code", challenge.required("developmentCode").stringValue());
    }

    private long balance(User user) throws Exception {
        return expect(call("GET", "/me/wallet", user, null, null), 200).required("balanceMinor").longValue();
    }

    private HttpResponse<String> transfer(User from, User to, long amount, String key) throws Exception {
        return call("POST", "/transfers", from, key, Map.of("recipientPhone", to.phone(), "amountMinor", amount));
    }

    private JsonNode newRequest(User requester, User payer, long amount) throws Exception {
        return expect(call("POST", "/payment-requests", requester, newKey(),
                Map.of("payerPhone", payer.phone(), "amountMinor", amount)), 201);
    }

    private HashSet<String> idsAcrossPages(String path, User user) throws Exception {
        var ids = new HashSet<String>();
        String next = null;
        do {
            String url = next == null ? path : path + "&cursor=" + encode(next);
            var page = expect(call("GET", url, user, null, null), 200);
            for (var item : page.required("items")) {
                assertTrue(ids.add(item.required("id").stringValue()), "Duplicate result across pages");
            }
            next = page.required("nextCursor").stringValue(null);
        } while (next != null);
        return ids;
    }

    private HttpResponse<String> call(String method, String path, User user, String key, Object body)
            throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1" + path))
                .timeout(Duration.ofSeconds(10));
        if (user != null) {
            request.header("Authorization", "Bearer " + user.token());
        }
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        if (body == null) {
            request.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            request.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        }
        return CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode expect(HttpResponse<String> response, int status) {
        assertEquals(status, response.statusCode(), response::body);
        return JSON.readTree(response.body());
    }

    private static void assertProblem(HttpResponse<String> response, int status, String code) {
        assertEquals(code, expect(response, status).required("code").stringValue());
    }

    private static <T> List<T> concurrently(Callable<T> first, Callable<T> second) throws Exception {
        try (var workers = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            var left = workers.submit(() -> {
                start.await();
                return first.call();
            });
            var right = workers.submit(() -> {
                start.await();
                return second.call();
            });
            start.countDown();
            return List.of(left.get(15, TimeUnit.SECONDS), right.get(15, TimeUnit.SECONDS));
        }
    }

    private static Map<String, String> credentials(String phone) {
        return Map.of("phone", phone, "password", PASSWORD);
    }

    private static String newPhone() {
        return "+1555" + ThreadLocalRandom.current().nextLong(1_000_000_000L, 10_000_000_000L);
    }

    private static String newKey() {
        return UUID.randomUUID().toString();
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private record User(String phone, String token, String id) {
    }
}
