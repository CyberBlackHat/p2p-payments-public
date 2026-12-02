package com.example.playground.identity;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.time.Duration;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1")
class IdentityController {
    private final RegistrationService registration;
    private final SessionService sessions;
    private final IdentityRateLimiter rateLimiter;

    IdentityController(RegistrationService registration, SessionService sessions, IdentityRateLimiter rateLimiter) {
        this.registration = registration;
        this.sessions = sessions;
        this.rateLimiter = rateLimiter;
    }

    @PostMapping("/users")
    @ResponseStatus(HttpStatus.ACCEPTED)
    RegistrationService.RegistrationChallenge register(@RequestBody RegisterRequest input, HttpServletRequest request) {
        registration.requireVerificationDelivery();
        rateLimiter.check("register-address", request.getRemoteAddr(), 20, Duration.ofHours(1));
        String phone = PhoneNumbers.canonical(text(input.phone()));
        rateLimiter.check("register-phone", phone, 5, Duration.ofHours(1));
        return registration.register(phone, text(input.displayName()), text(input.password()));
    }

    @PostMapping("/users/verify-phone")
    ResponseEntity<AccountProfile> verify(@RequestBody VerifyRequest input, HttpServletRequest request) {
        registration.requireVerificationDelivery();
        rateLimiter.check("verify-address", request.getRemoteAddr(), 60, Duration.ofMinutes(10));
        AccountProfile profile = registration.verify(input.challengeId(), text(input.code())).resolve();
        return ResponseEntity.created(URI.create("/api/v1/me")).body(profile);
    }

    @PostMapping("/auth/sessions")
    SessionService.LoginResponse login(@RequestBody LoginRequest input, HttpServletRequest request) {
        rateLimiter.check("login-address", request.getRemoteAddr(), 30, Duration.ofMinutes(5));
        String phone = PhoneNumbers.canonical(text(input.phone()));
        rateLimiter.check("login-phone", phone, 10, Duration.ofMinutes(5));
        return sessions.login(phone, text(input.password()));
    }

    @DeleteMapping("/auth/sessions/current")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void logout(Authentication authentication) {
        sessions.revoke((byte[]) authentication.getCredentials());
    }

    @GetMapping("/me")
    AccountProfile profile(@AuthenticationPrincipal UUID userId) {
        return sessions.profile(userId);
    }

    @PostMapping("/users/lookup")
    SessionService.RecipientProfile lookup(@AuthenticationPrincipal UUID userId, @RequestBody LookupRequest input) {
        String phone = PhoneNumbers.canonical(text(input.phone()));
        rateLimiter.checkRecipientResolution(userId);
        return sessions.lookup(phone);
    }

    private static String text(JsonNode value) {
        return value != null && value.isString() ? value.stringValue() : null;
    }

    record RegisterRequest(JsonNode phone, JsonNode displayName, JsonNode password) {
    }

    record VerifyRequest(UUID challengeId, JsonNode code) {
    }

    record LoginRequest(JsonNode phone, JsonNode password) {
    }

    record LookupRequest(JsonNode phone) {
    }
}
