package dev.pointsman.gateway.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * THE STREAM'S SETTLEMENT MUST NOT READ THE LIVE SERVLET RESPONSE.
 *
 * <p>Mixed-workload smoke of 16 September: 143 of 30,001 streams that the client read to {@code [DONE]} had no ledger
 * row, no settled dispatch and a budget reservation still held (the key's counter ran $0.35 ahead of the ledger). The
 * gateway logs held one {@code onErrorDropped} per case:
 *
 * <pre>
 *   IllegalStateException: The response object has been recycled and is no longer associated with this facade
 *     at ResponseFacade.getStatus
 *     at ChatCompletionsController.lambda$buildSseEmitter (the doFinally settlement)
 * </pre>
 *
 * The clean path's terminal consumer calls {@code emitter.complete()}, which hands the response back to the container;
 * Reactor then runs {@code doFinally}. Reading {@code servletResponse} there races Tomcat recycling it, and when the
 * race is lost the lambda throws before any settlement runs - silently, because Reactor drops the error.
 *
 * <p>The race is roughly one stream in two hundred under load, so a behavioural test would be a flaky one. This pins
 * the rule itself, deterministically: the settlement block reads the status the request's own callbacks recorded, and
 * never the response object. It reads the shipped source, and its canary proves the block it inspected is the real
 * settlement rather than an empty match.
 */
class StreamSettlementResponseGuardTest {

    private static final Path CONTROLLER =
            Path.of("src/main/java/dev/pointsman/gateway/api/ChatCompletionsController.java");
    private static final String ANCHOR = ".doFinally(signalType -> ";

    @Test
    @DisplayName("the stream's doFinally settlement never touches servletResponse, which may already be recycled")
    void settlementDoesNotReadTheRecycledResponse() throws Exception {
        String block = doFinallyBlock(Files.readString(CONTROLLER));

        // Canary: the block really is the settlement - it writes the ledger and settles the serving dispatch.
        assertThat(block).contains("usageRecorder.record(").contains("settleDispatch(");
        assertThat(block)
                .as("doFinally runs after emitter.complete() has handed the response back to the container")
                .doesNotContain("servletResponse.");
    }

    @Test
    @DisplayName("the stream's settlement runs where the cancel that triggered it cannot interrupt it")
    void settlementRunsOnAnUninterruptibleThread() throws Exception {
        // Two-hour mixed soaks: the dispose interrupted the worker doFinally settles on; a journal write closed and five
        // budget reconciles failed as "Redis command interrupted", holding their reservations.
        String source = Files.readString(CONTROLLER);
        int anchor = source.indexOf(ANCHOR);
        assertThat(anchor).isNotNegative();
        String opening = source.substring(anchor, anchor + ANCHOR.length() + 120);
        assertThat(opening).as("doFinally hands its whole settlement to the lifecycle-owned settlement executor, "
                        + "with the request's accepted-work ticket so a shutdown waits for it")
                .contains("streamSettlement.settle(accepted, () -> {");
    }

    @Test
    @DisplayName("the stream's settlement does not depend on its upstream's cancel returning normally")
    void settlementSitsAboveCancelContainment() throws Exception {
        // cqb2-g4drv, 7 October 2026: an upstream cancel threw and doFinally, which cancels upstream before its callback,
        // never settled the request. The containment must wrap the stream that the settling doFinally is applied to.
        String source = Files.readString(CONTROLLER);
        int anchor = source.indexOf(ANCHOR);
        int subscribed = source.lastIndexOf("subscription.update(", anchor);
        assertThat(subscribed).as("the subscribed chain that carries the settlement").isNotNegative();
        String chain = source.substring(subscribed, anchor);
        assertThat(chain).as("CancelContainment wraps streamFlux directly beneath the settlement")
                .contains("subscription.update(dev.pointsman.gateway.streaming.CancelContainment.contain(streamFlux,")
                .doesNotContain(".subscribe(");
    }

    /** The settlement body from its opening brace to the matching one, line comments removed before braces are counted. */
    static String doFinallyBlock(String source) {
        int start = source.indexOf(ANCHOR);
        assertThat(start).as("the streaming settlement anchor").isNotNegative();
        assertThat(source.indexOf(ANCHOR, start + 1)).as("exactly one doFinally settlement").isNegative();
        // The settlement body opens at the first brace after the anchor (the lambda doFinally hands to its runner).
        int open = source.indexOf('{', start + ANCHOR.length());
        StringBuilder code = new StringBuilder();
        for (String line : source.substring(open + 1).split("\n", -1)) {
            int comment = line.indexOf("//");
            code.append(comment >= 0 ? line.substring(0, comment) : line).append('\n');
        }
        int depth = 1;
        for (int i = 0; i < code.length(); i++) {
            char c = code.charAt(i);
            if (c == '{') depth++;
            if (c == '}' && --depth == 0) return code.substring(0, i);
        }
        throw new AssertionError("the doFinally block never closes");
    }
}
