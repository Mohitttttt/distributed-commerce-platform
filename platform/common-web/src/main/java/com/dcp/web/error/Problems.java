package com.dcp.web.error;

import com.dcp.web.correlation.CorrelationIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;

/** Builds the platform's RFC 9457 problem bodies (PROJECT_SPEC.md §11). */
public final class Problems {

    public static final String MEDIA_TYPE = "application/problem+json";
    private static final String TYPE_PREFIX = "urn:problem-type:dcp:";

    private Problems() {
    }

    public static URI type(String slug) {
        return URI.create(TYPE_PREFIX + slug);
    }

    public static ProblemDetail problem(HttpStatusCode status, String typeSlug, String title, String detail,
                                        HttpServletRequest request) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(type(typeSlug));
        problem.setTitle(title);
        decorate(problem, request);
        return problem;
    }

    /** Adds {@code instance} and {@code correlationId}; used for every problem the platform emits. */
    public static void decorate(ProblemDetail problem, HttpServletRequest request) {
        if (request != null) {
            problem.setInstance(URI.create(request.getRequestURI()));
            String correlationId = CorrelationIdFilter.of(request);
            if (correlationId != null) {
                problem.setProperty("correlationId", correlationId);
            }
        }
    }

    /** Flattened JSON form, for writers that bypass Spring MVC (security entry points). */
    public static Map<String, Object> asMap(ProblemDetail problem) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", problem.getType().toString());
        body.put("title", problem.getTitle());
        body.put("status", problem.getStatus());
        body.put("detail", problem.getDetail());
        if (problem.getInstance() != null) {
            body.put("instance", problem.getInstance().toString());
        }
        if (problem.getProperties() != null) {
            body.putAll(problem.getProperties());
        }
        return body;
    }

    /** One entry of the {@code errors[]} member for validation failures. */
    public record FieldError(String field, String message) {
    }

    public static void setErrors(ProblemDetail problem, List<FieldError> errors) {
        problem.setProperty("errors", errors);
    }
}
