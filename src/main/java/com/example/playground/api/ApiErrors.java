package com.example.playground.api;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;
import org.springframework.web.context.request.WebRequest;

@RestControllerAdvice
class ApiErrors extends ResponseEntityExceptionHandler {
    private static final Logger LOG = LoggerFactory.getLogger(ApiErrors.class);

    @ExceptionHandler(ApiException.class)
    ResponseEntity<ProblemDetail> businessError(ApiException failure) {
        return response(failure.status(), failure.code(), failure.getMessage());
    }

    @ExceptionHandler({DataAccessResourceFailureException.class, CannotCreateTransactionException.class,
            TransactionSystemException.class, TransientDataAccessException.class})
    ResponseEntity<ProblemDetail> retryableFailure() {
        return response(503, "SERVICE_UNAVAILABLE", "The service is temporarily unavailable. Try again.");
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ProblemDetail> unexpectedFailure(Exception exception) {
        LOG.error("Unexpected API failure ({})", exception.getClass().getSimpleName());
        return response(500, "INTERNAL_ERROR", "The operation could not be completed.");
    }

    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception exception, Object body,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        ProblemDetail safe = ProblemDetail.forStatusAndDetail(status, switch (status.value()) {
            case 400 -> "The request is malformed or contains an invalid parameter.";
            case 404 -> "The requested resource could not be found.";
            case 405 -> "The HTTP method is not allowed for this resource.";
            case 406 -> "The requested response format is unavailable.";
            case 415 -> "The content type is not supported.";
            default -> "The operation could not be completed.";
        });
        safe.setProperty("code", switch (status.value()) {
            case 400 -> "INVALID_REQUEST";
            case 404 -> "NOT_FOUND";
            case 405 -> "METHOD_NOT_ALLOWED";
            case 406 -> "NOT_ACCEPTABLE";
            case 415 -> "UNSUPPORTED_MEDIA_TYPE";
            default -> "REQUEST_FAILED";
        });
        return super.handleExceptionInternal(exception, safe, headers, status, request);
    }

    private static ResponseEntity<ProblemDetail> response(int status, String code, String detail) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatusCode.valueOf(status), detail);
        problem.setProperty("code", code);
        return ResponseEntity.of(problem).build();
    }
}
