package dev.pointsman.gateway.proxy;

import dev.pointsman.gateway.api.dto.*;
import dev.pointsman.gateway.pipeline.ExecutionResult;
import dev.pointsman.gateway.ratelimit.TokenEstimator;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.*;
import java.util.*;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class MissingUsageAndLogprobsTest {
    @Test
    void emptySdkUsageIsAbsenceAndTheEstimateHasAnHonestProvenance() {
        var response = new ChatResponse(List.of(new Generation(new AssistantMessage("some generated output"))),
                ChatResponseMetadata.builder().usage(new EmptyUsage()).build());
        var mapped = OpenAiDtoMapper.mapResponse(response, "m");
        assertThat(mapped.usage()).isNull();
        var request = new ChatCompletionRequest("m", List.of(new ChatMessage("user", "a real prompt")), 30, null, false);
        var estimate = new TokenEstimator(4096).estimateUsage(request, mapped);
        var result = ExecutionResult.upstream("m", null, UUID.randomUUID(), estimate, BigDecimal.ONE);
        assertThat(result.provenance()).isEqualTo(ExecutionResult.Provenance.ESTIMATED);
        assertThat(result.promptTokens()).isPositive();
        assertThat(result.completionTokens()).isPositive();
        assertThat(result.cost()).isEqualByComparingTo(BigDecimal.ONE);
        assertThat(ExecutionResult.cache("m", estimate).provenance())
                .isEqualTo(ExecutionResult.Provenance.ESTIMATED);
    }

    @Test
    void choiceLogprobsSurviveTheSyncAndStreamingWire() throws Exception {
        var probs = Map.of("content", List.of(Map.of("token", "hello", "logprob", -0.1)));
        var generation = new Generation(new AssistantMessage("hello"),
                ChatGenerationMetadata.builder().metadata("logprobs", probs).build());
        var response = new ChatResponse(List.of(generation));
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var sync = mapper.valueToTree(OpenAiDtoMapper.mapResponse(response, "m"));
        var stream = mapper.valueToTree(OpenAiDtoMapper.mapChunk(response, "m", "id", 0, false));
        assertThat(sync.at("/choices/0/logprobs/content/0/token").asText()).isEqualTo("hello");
        assertThat(stream.at("/choices/0/logprobs/content/0/token").asText()).isEqualTo("hello");
    }
}
