package dev.pointsman.gateway.quality;

/**
 * A typed refusal from the quality-evidence or quality-policy paths: an HTTP status and a CLOSED reason code. The
 * code is safe to return and to use as a metric label; the message is operator-readable and never echoes payload.
 */
public class QualityRefusal extends RuntimeException {

    private final int status;
    private final String code;

    public QualityRefusal(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }
}
