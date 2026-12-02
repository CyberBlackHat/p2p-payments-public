package com.example.playground.payments;

import com.example.playground.api.ApiException;
import com.example.playground.identity.IdentityRateLimiter;
import com.example.playground.identity.PhoneNumbers;
import com.example.playground.payments.IdempotencyService.Operation;
import com.example.playground.payments.IdempotencyService.Response;
import com.example.playground.payments.PaymentCommands.Decision;
import com.example.playground.payments.PaymentViews.Movement;
import com.example.playground.payments.PaymentViews.Page;
import com.example.playground.payments.PaymentViews.Request;
import com.example.playground.payments.PaymentViews.Wallet;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1")
public class PaymentController {
    private static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    private static final Set<String> REQUEST_ROLES = Set.of("sent", "received");
    private static final Set<String> REQUEST_STATUSES = Set.of("PENDING", "ACCEPTED", "REJECTED");

    private final PaymentCommands commands;
    private final PaymentQueries queries;
    private final IdempotencyService idempotency;
    private final IdentityRateLimiter rateLimiter;

    PaymentController(PaymentCommands commands, PaymentQueries queries, IdempotencyService idempotency,
                      IdentityRateLimiter rateLimiter) {
        this.commands = commands;
        this.queries = queries;
        this.idempotency = idempotency;
        this.rateLimiter = rateLimiter;
    }

    @GetMapping("/me/wallet")
    Wallet wallet(@AuthenticationPrincipal UUID actor) {
        return queries.wallet(actor);
    }

    @PostMapping("/transfers")
    ResponseEntity<String> transfer(@AuthenticationPrincipal UUID actor,
                                    @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String key,
                                    @RequestBody TransferInput input) {
        String phone = PhoneNumbers.canonical(input.recipientPhone());
        long amount = amount(input.amountMinor());
        rateLimiter.checkRecipientResolution(actor);
        var response = idempotency.execute(actor, Operation.DIRECT_TRANSFER, key, phone + ":" + amount,
                () -> commands.transfer(actor, phone, amount));
        return json(response).location(URI.create("/api/v1/transfers/" + idempotency.resourceId(response)))
                .body(response.body());
    }

    @GetMapping("/transfers/{id}")
    Movement transfer(@AuthenticationPrincipal UUID actor, @PathVariable UUID id) {
        return queries.transfer(actor, id);
    }

    @PostMapping("/payment-requests")
    ResponseEntity<String> createRequest(@AuthenticationPrincipal UUID actor,
                                         @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String key,
                                         @RequestBody RequestInput input) {
        String phone = PhoneNumbers.canonical(input.payerPhone());
        long amount = amount(input.amountMinor());
        rateLimiter.checkRecipientResolution(actor);
        var response = idempotency.execute(actor, Operation.CREATE_PAYMENT_REQUEST, key, phone + ":" + amount,
                () -> commands.requestMoney(actor, phone, amount));
        return json(response).location(URI.create("/api/v1/payment-requests/" + idempotency.resourceId(response)))
                .body(response.body());
    }

    @GetMapping("/payment-requests/{id}")
    Request request(@AuthenticationPrincipal UUID actor, @PathVariable UUID id) {
        return queries.paymentRequest(actor, id);
    }

    @PostMapping("/payment-requests/{id}/accept")
    ResponseEntity<String> accept(@AuthenticationPrincipal UUID actor, @PathVariable UUID id,
                                  @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String key) {
        var response = idempotency.execute(actor, Operation.ACCEPT_PAYMENT_REQUEST, key, id.toString(),
                () -> commands.decideRequest(actor, id, Decision.ACCEPTED));
        return json(response).body(response.body());
    }

    @PostMapping("/payment-requests/{id}/reject")
    ResponseEntity<String> reject(@AuthenticationPrincipal UUID actor, @PathVariable UUID id,
                                  @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String key) {
        var response = idempotency.execute(actor, Operation.REJECT_PAYMENT_REQUEST, key, id.toString(),
                () -> commands.decideRequest(actor, id, Decision.REJECTED));
        return json(response).body(response.body());
    }

    @GetMapping("/me/transactions")
    Page<Movement> history(@AuthenticationPrincipal UUID actor,
                           @RequestParam(defaultValue = "50") int limit,
                           @RequestParam(required = false) String cursor) {
        return queries.history(actor, PaymentPage.parse(limit, cursor, "v1:transactions:" + actor));
    }

    @GetMapping("/me/payment-requests")
    Page<Request> requests(@AuthenticationPrincipal UUID actor,
                           @RequestParam(defaultValue = "50") int limit,
                           @RequestParam(required = false) String cursor,
                           @RequestParam(required = false) String role,
                           @RequestParam(required = false) String status) {
        if (role != null && !REQUEST_ROLES.contains(role)) {
            throw new ApiException(400, "INVALID_ROLE", "Use sent or received for the role filter.");
        }
        if (status != null && !REQUEST_STATUSES.contains(status)) {
            throw new ApiException(400, "INVALID_REQUEST_STATUS", "The request status filter is invalid.");
        }
        String roleFilter = role == null ? "all" : role;
        String scope = "v1:requests:" + actor + ":" + roleFilter + ":" + status;
        return queries.paymentRequests(actor, PaymentPage.parse(limit, cursor, scope), roleFilter, status);
    }

    private static ResponseEntity.BodyBuilder json(Response response) {
        return ResponseEntity.status(response.status()).contentType(MediaType.APPLICATION_JSON);
    }

    private static long amount(JsonNode value) {
        if (value == null || !value.isIntegralNumber() || !value.canConvertToLong()) {
            throw invalidAmount();
        }
        long amount = value.longValue();
        if (amount < 1 || amount > PaymentCommands.MAX_PAYMENT_MINOR) {
            throw invalidAmount();
        }
        return amount;
    }

    private static ApiException invalidAmount() {
        return new ApiException(400, "INVALID_AMOUNT", "Amount must be an integer from 1 to 100000000 agorot.");
    }

    record TransferInput(String recipientPhone, JsonNode amountMinor) {
    }

    record RequestInput(String payerPhone, JsonNode amountMinor) {
    }
}
