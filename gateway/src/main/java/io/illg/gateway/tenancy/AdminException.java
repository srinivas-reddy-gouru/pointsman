package io.illg.gateway.tenancy;

import org.springframework.http.HttpStatus;

/**
 * A control-plane (admin API) error carrying the HTTP status and OpenAI-style {@code type} to
 * return to the caller. Thrown by {@link AdminService} for expected failures — an unknown tenant or
 * key (404), a duplicate username (409) — so they surface as precise client errors rather than the
 * global 502 catch-all.
 */
public class AdminException extends RuntimeException {

    private final HttpStatus status;
    private final String type;

    public AdminException(HttpStatus status, String type, String message) {
        super(message);
        this.status = status;
        this.type = type;
    }

    public static AdminException notFound(String message) {
        return new AdminException(HttpStatus.NOT_FOUND, "not_found_error", message);
    }

    public static AdminException conflict(String message) {
        return new AdminException(HttpStatus.CONFLICT, "conflict_error", message);
    }

    public HttpStatus getStatus() {
        return status;
    }

    public String getType() {
        return type;
    }
}
