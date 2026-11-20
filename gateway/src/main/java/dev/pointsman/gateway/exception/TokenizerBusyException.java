package dev.pointsman.gateway.exception;

/** Bounded CPU admission for optional tokenization; callers can retry. */
public final class TokenizerBusyException extends GatewayException {
    public TokenizerBusyException() {
        super("Tokenizer capacity is busy; retry the request", null, null, 503, "overloaded_error", ErrorCodes.TOKENIZER_BUSY, null);
    }
    @Override public boolean isRetryable() { return true; }
}
