package dev.pointsman.gateway.cache;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.List;

/**
 * Calls the policy-service to condense a conversation for the model-backed context modes
 * ({@link ContextMode#SUMMARIZE} / {@link ContextMode#SELECTIVE}). The heavy summarization /
 * importance-pruning models live in the Python policy-service (which can use the exact libraries
 * GPTCache uses); the gateway just sends the messages and receives the {@code embedding_content} to
 * embed. Keeps multi-GB model weights out of the JVM and reuses the policy-service deployment.
 *
 * <h2>Fail-open</h2>
 * <p>{@link #process} throws on any error (timeout, 5xx, model deps not installed → 503). The caller
 * ({@link ContextResolver}) catches it and falls back to {@link ContextMode#EXACT_PREFIX}, so a
 * policy-service outage degrades summarize/selective hit-rate to ~0 but never affects correctness.
 *
 * <h2>Memoisation</h2>
 * <p>A small short-TTL cache keyed by (mode, conversation) collapses the lookup-then-store double call
 * for one request into a single model invocation.
 */
@Component
public class CacheContextClient {

    private final RestClient client;
    private final Cache<String, String> memo;

    public CacheContextClient(dev.pointsman.gateway.config.PolicyServiceEndpoint endpoint, int timeoutMs) {
        this(endpoint, timeoutMs, 1000, 120000);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public CacheContextClient(
            dev.pointsman.gateway.config.PolicyServiceEndpoint endpoint,
            @Value("${pointsman.cache.context.timeout-ms:2000}") int timeoutMs,
            @Value("${pointsman.cache.context.memo-max-size:1000}") long memoMaxSize,
            @Value("${pointsman.cache.context.memo-ttl-ms:120000}") long memoTtlMs) {
        if (timeoutMs < 1 || memoMaxSize < 1 || memoTtlMs < 1)
            throw new IllegalArgumentException("pointsman.cache.context timeout-ms, memo-max-size and memo-ttl-ms must be positive");
        String baseUrl = endpoint.baseUrl();
        SimpleClientHttpRequestFactory rf = new SimpleClientHttpRequestFactory();
        rf.setConnectTimeout(Duration.ofMillis(timeoutMs));
        rf.setReadTimeout(Duration.ofMillis(timeoutMs));
        this.client = RestClient.builder().baseUrl(baseUrl).requestFactory(rf).build();
        // Same conversation is processed twice per miss (lookup then store); memoise briefly so the
        // model runs once. Small + short-lived: this is a de-dup window, not a second cache.
        this.memo = Caffeine.newBuilder()
                .maximumSize(memoMaxSize)
                .expireAfterWrite(Duration.ofMillis(memoTtlMs))
                .build();
    }

    /**
     * Condense {@code request}'s conversation via the policy-service and return the text to embed.
     * @throws RuntimeException on any transport/server error (caller must fail open)
     */
    public String process(ChatCompletionRequest request, ContextMode mode) {
        String key = memoKey(request, mode);
        String cached = memo.getIfPresent(key);
        if (cached != null) {
            return cached;
        }
        ContextResponse resp = client.post()
                .uri("/context/process")
                .contentType(MediaType.APPLICATION_JSON)
                .body(new ContextRequest(mode.name().toLowerCase(java.util.Locale.ROOT), toMsgs(request)))
                .retrieve()
                .body(ContextResponse.class);
        if (resp == null || resp.embedding_content() == null || resp.embedding_content().isBlank()) {
            throw new IllegalStateException("policy /context/process returned empty embedding_content");
        }
        memo.put(key, resp.embedding_content());
        return resp.embedding_content();
    }

    private static final String SEP = "\u001f"; // unit separator

    private static String memoKey(ChatCompletionRequest request, ContextMode mode) {
        StringBuilder sb = new StringBuilder(mode.name());
        for (ChatMessage m : request.messages()) {
            sb.append(SEP).append(m.role()).append(SEP).append(m.content());
        }
        return CacheKeys.hex(CacheKeys.sha256(sb.toString()));
    }

    private static List<Msg> toMsgs(ChatCompletionRequest request) {
        return request.messages().stream().map(m -> new Msg(m.role(), m.content())).toList();
    }

    record ContextRequest(String mode, List<Msg> messages) { }

    record Msg(String role, String content) { }

    record ContextResponse(String embedding_content) { }
}
