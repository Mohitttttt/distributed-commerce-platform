package com.dcp.web.error;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import java.util.Comparator;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * Shared RFC 9457 error mapping (AGENTS.md §5, PROJECT_SPEC.md §11). Every error carries
 * {@code type}, {@code title}, {@code status}, {@code detail}, {@code instance} and
 * {@code correlationId}; validation failures add {@code errors[]}. Stack traces, SQL and class
 * names never reach clients.
 */
@RestControllerAdvice
public class ProblemDetailsAdvice extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ProblemDetailsAdvice.class);

    @ExceptionHandler(ApiException.class)
    ResponseEntity<ProblemDetail> handleApiException(ApiException ex, HttpServletRequest request) {
        ProblemDetail problem = Problems.problem(ex.status(), ex.type(), ex.title(), ex.getMessage(), request);
        return respond(ex.status(), problem, new HttpHeaders());
    }

    @ExceptionHandler(ConstraintViolationException.class)
    ResponseEntity<ProblemDetail> handleConstraintViolation(ConstraintViolationException ex,
                                                           HttpServletRequest request) {
        ProblemDetail problem = validationProblem(request);
        Problems.setErrors(problem, ex.getConstraintViolations().stream()
                .map(violation -> new Problems.FieldError(violation.getPropertyPath().toString(), violation.getMessage()))
                .sorted(Comparator.comparing(Problems.FieldError::field))
                .toList());
        return respond(HttpStatus.BAD_REQUEST, problem, new HttpHeaders());
    }

    /** Last resort: a generic 500 that reveals nothing. Security exceptions are left to Spring Security. */
    @ExceptionHandler(Exception.class)
    ResponseEntity<ProblemDetail> handleUnexpected(Exception ex, HttpServletRequest request) throws Exception {
        if (ex instanceof AccessDeniedException || ex instanceof AuthenticationException) {
            throw ex;
        }
        log.error("Unhandled exception", ex);
        ProblemDetail problem = Problems.problem(HttpStatus.INTERNAL_SERVER_ERROR, "internal-error",
                "Internal error", "The request could not be completed.", request);
        return respond(HttpStatus.INTERNAL_SERVER_ERROR, problem, new HttpHeaders());
    }

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException ex,
                                                                  HttpHeaders headers, HttpStatusCode status,
                                                                  WebRequest request) {
        ProblemDetail problem = validationProblem(servletRequest(request));
        List<Problems.FieldError> errors = ex.getBindingResult().getFieldErrors().stream()
                .map(error -> new Problems.FieldError(error.getField(), error.getDefaultMessage()))
                .sorted(Comparator.comparing(Problems.FieldError::field))
                .toList();
        Problems.setErrors(problem, errors);
        return new ResponseEntity<>(problem, problemHeaders(headers), HttpStatus.BAD_REQUEST);
    }

    @Override
    protected ResponseEntity<Object> handleHandlerMethodValidationException(HandlerMethodValidationException ex,
                                                                            HttpHeaders headers,
                                                                            HttpStatusCode status,
                                                                            WebRequest request) {
        ProblemDetail problem = validationProblem(servletRequest(request));
        List<Problems.FieldError> errors = ex.getParameterValidationResults().stream()
                .flatMap(result -> result.getResolvableErrors().stream()
                        .map(error -> new Problems.FieldError(
                                result.getMethodParameter().getParameterName(), error.getDefaultMessage())))
                .sorted(Comparator.comparing(Problems.FieldError::field))
                .toList();
        Problems.setErrors(problem, errors);
        return new ResponseEntity<>(problem, problemHeaders(headers), HttpStatus.BAD_REQUEST);
    }

    /** Framework-mapped exceptions (malformed JSON, wrong method, …) get the same decoration. */
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception ex, Object body, HttpHeaders headers,
                                                             HttpStatusCode statusCode, WebRequest request) {
        ProblemDetail problem = body instanceof ProblemDetail detail
                ? detail
                : ProblemDetail.forStatus(statusCode);
        if (problem.getType() == null || "about:blank".equals(problem.getType().toString())) {
            problem.setType(Problems.type(HttpStatus.resolve(statusCode.value()) == null
                    ? "error"
                    : HttpStatus.valueOf(statusCode.value()).name().toLowerCase().replace('_', '-')));
        }
        Problems.decorate(problem, servletRequest(request));
        return new ResponseEntity<>(problem, problemHeaders(headers), statusCode);
    }

    private static ProblemDetail validationProblem(HttpServletRequest request) {
        return Problems.problem(HttpStatus.BAD_REQUEST, "validation-failed", "Validation failed",
                "One or more fields are invalid.", request);
    }

    private static ResponseEntity<ProblemDetail> respond(HttpStatusCode status, ProblemDetail problem,
                                                         HttpHeaders headers) {
        return new ResponseEntity<>(problem, problemHeaders(headers), status);
    }

    private static HttpHeaders problemHeaders(HttpHeaders headers) {
        HttpHeaders result = new HttpHeaders();
        if (headers != null) {
            result.putAll(headers);
        }
        result.setContentType(MediaType.APPLICATION_PROBLEM_JSON);
        return result;
    }

    private static HttpServletRequest servletRequest(WebRequest request) {
        return request instanceof ServletWebRequest servlet ? servlet.getRequest() : null;
    }
}
