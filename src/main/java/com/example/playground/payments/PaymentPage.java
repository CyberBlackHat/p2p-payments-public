package com.example.playground.payments;

import com.example.playground.api.ApiException;
import com.example.playground.payments.PaymentViews.Page;

import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

record PaymentPage(int limit, PaymentPage.Position after, String scope) {
    private static final Instant FIRST_SUPPORTED_TIME = Instant.parse("0001-01-01T00:00:00Z");
    private static final Instant END_SUPPORTED_TIME = Instant.parse("+10000-01-01T00:00:00Z");

    static PaymentPage parse(int limit, String cursor, String scope) {
        if (limit < 1 || limit > 100) {
            throw new ApiException(400, "INVALID_PAGE_SIZE", "The page limit must be between 1 and 100.");
        }
        if (cursor == null) {
            return new PaymentPage(limit, null, scope);
        }
        if (cursor.length() > 256) {
            throw invalidCursor();
        }

        try {
            var decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            var fields = decoded.split("\\|", -1);
            if (fields.length != 3 || !scope.equals(fields[0])) {
                throw invalidCursor();
            }
            Instant time = Instant.parse(fields[1]);
            if (time.isBefore(FIRST_SUPPORTED_TIME) || !time.isBefore(END_SUPPORTED_TIME)) {
                throw invalidCursor();
            }
            return new PaymentPage(limit, new Position(time, UUID.fromString(fields[2])), scope);
        } catch (IllegalArgumentException | DateTimeException exception) {
            throw invalidCursor();
        }
    }

    private static ApiException invalidCursor() {
        return new ApiException(400, "INVALID_CURSOR", "The cursor is invalid for this list.");
    }

    int fetchSize() {
        return limit + 1;
    }

    <T> Page<T> finish(List<T> rows, Function<T, Position> identify) {
        if (rows.size() <= limit) {
            return new Page<>(rows, null);
        }
        var last = identify.apply(rows.get(limit - 1));
        var raw = scope + "|" + last.time + "|" + last.id;
        var cursor = Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
        return new Page<>(List.copyOf(rows.subList(0, limit)), cursor);
    }

    record Position(Instant time, UUID id) {
        OffsetDateTime utcTime() {
            return time.atOffset(ZoneOffset.UTC);
        }
    }
}
