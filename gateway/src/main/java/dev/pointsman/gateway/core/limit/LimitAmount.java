package dev.pointsman.gateway.core.limit;

/** What a limit rule counts. {@code COST} counts money; the rest count events or tokens. */
public enum LimitAmount {
    REQUESTS, TOKENS, INPUT_TOKENS, OUTPUT_TOKENS, COST
}
