package com.dcp.web.error;

import org.springframework.http.HttpStatus;

/**
 * A failure that maps to an RFC 9457 problem response. {@code type} is a short stable slug; the
 * full problem type URI is {@code urn:problem-type:dcp:<type>}. {@code detail} is shown to clients,
 * so it must never contain internal data.
 */
public class ApiException extends RuntimeException {

    private final HttpStatus status;
    private final String type;
    private final String title;

    public ApiException(HttpStatus status, String type, String title, String detail) {
        super(detail);
        this.status = status;
        this.type = type;
        this.title = title;
    }

    public HttpStatus status() {
        return status;
    }

    public String type() {
        return type;
    }

    public String title() {
        return title;
    }
}
