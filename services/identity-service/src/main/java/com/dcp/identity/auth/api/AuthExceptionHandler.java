package com.dcp.identity.auth.api;

import com.dcp.web.error.Problems;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Problem responses specific to the auth API; runs before the shared advice. */
@RestControllerAdvice(assignableTypes = AuthController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
class AuthExceptionHandler {

    @ExceptionHandler(AuthController.TooManyRequests.class)
    ResponseEntity<ProblemDetail> tooManyRequests(AuthController.TooManyRequests ex, HttpServletRequest request) {
        ProblemDetail problem = Problems.problem(HttpStatus.TOO_MANY_REQUESTS, "rate-limited", "Too many requests",
                "Too many attempts from this address. Retry later.", request);
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .headers(AuthController.retryAfter(ex.retryAfterSeconds()))
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }

    @ExceptionHandler(AuthController.ValidationProblem.class)
    ResponseEntity<ProblemDetail> validation(AuthController.ValidationProblem ex) {
        return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_PROBLEM_JSON).body(ex.problem());
    }
}
