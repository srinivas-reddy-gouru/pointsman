package dev.pointsman.gateway.routing;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.ratelimit.TokenEstimator;
import dev.pointsman.gateway.registry.CapabilityVector.Modality;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * T-3 unit — REQ-S3-01: requires(r) is built from the PARSED body (the wire shape, deserialized
 * exactly as production does), covering every part-type mapping the extractor claims: image /
 * audio / pdf families, unknown types counted-but-inert, TEXT implicit, and the context/output
 * floors from the token estimator + {@code max_tokens}.
 */
class RequirementsExtractorTest {

    private final ObjectMapper json = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final RequirementsExtractor extractor =
            new RequirementsExtractor(new TokenEstimator(512), meters);

    private Requirements extract(String body) {
        try {
            return extractor.extract(json.readValue(body, ChatCompletionRequest.class));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void plainTextClaimsOnlyTheImplicitTextModality() {
        Requirements r = extract("""
                {"model":"m","messages":[{"role":"user","content":"hello"}]}""");
        // TEXT is implicit on the VECTOR side (every model handles text); requirements claim
        // only what narrows the universe — a plain text request demands nothing.
        assertThat(r.inputModalities()).isEmpty();
        assertThat(r.streaming()).isFalse();
    }

    @Test
    void everyDocumentedPartTypeMapsToItsModality() {
        Requirements r = extract("""
                {"model":"m","messages":[{"role":"user","content":[
                  {"type":"text","text":"look"},
                  {"type":"image_url","image_url":{"url":"https://x/i.png"}},
                  {"type":"input_audio","input_audio":{"data":"...","format":"wav"}},
                  {"type":"file","file":{"file_id":"f1"}}
                ]}]}""");
        assertThat(r.inputModalities())
                .containsExactlyInAnyOrder(Modality.IMAGE, Modality.AUDIO, Modality.PDF);
    }

    @Test
    void theAlternateSpellingsMapToo() {
        Requirements r = extract("""
                {"model":"m","messages":[{"role":"user","content":[
                  {"type":"input_image","image_url":{"url":"https://x/i.png"}},
                  {"type":"audio","input_audio":{"data":"...","format":"mp3"}},
                  {"type":"input_file","file":{"file_id":"f2"}},
                  {"type":"document","file":{"file_id":"f3"}}
                ]}]}""");
        assertThat(r.inputModalities())
                .containsExactlyInAnyOrder(Modality.IMAGE, Modality.AUDIO, Modality.PDF);
    }

    @Test
    void anUnknownPartTypeIsCountedButClaimsNothing() {
        double before = unknownParts();
        Requirements r = extract("""
                {"model":"m","messages":[{"role":"user","content":[
                  {"type":"hologram","data":"??"}
                ]}]}""");
        // Conservative-but-open: nothing claimed (the request stays servable by text models),
        // and the counter records that the wire grew a shape we don't classify yet.
        assertThat(r.inputModalities()).isEmpty();
        assertThat(unknownParts()).isGreaterThan(before);
    }

    @Test
    void streamingAndTheOutputFloorComeFromTheBody() {
        Requirements r = extract("""
                {"model":"m","stream":true,"max_tokens":2048,
                 "messages":[{"role":"user","content":"hi"}]}""");
        assertThat(r.streaming()).isTrue();
        assertThat(r.outputFloor()).isEqualTo(2048);
        assertThat(r.contextFloor()).isGreaterThan(0);   // estimator counted the prompt
    }

    private double unknownParts() {
        var counter = meters.find("gateway.requirements.unknown_part_types").counter();
        return counter == null ? 0.0 : counter.count();
    }

    // ── Commit 7: the flip ────────────────────────────────────────────────────

    @Test
    void aToolsBearingRequestRequiresTheToolsCapability() {
        Requirements r = extract("""
                {"model":"m","messages":[{"role":"user","content":"weather?"}],
                 "tools":[{"type":"function","function":{"name":"get_weather",
                   "description":"look it up","parameters":{"type":"object"}}}]}""");

        // THE ARC'S POINT. Everything before this commit made a tools request survivable; this is
        // where routing starts caring. A model that cannot serve tools must now be excluded rather
        // than silently answering without them - the silent answer is the dangerous outcome.
        assertThat(r.tools())
                .as("a non-empty tools array is a capability requirement")
                .isTrue();
    }

    @Test
    void aRequestWithNoToolsRequiresNothingNew() {
        Requirements r = extract("""
                {"model":"m","messages":[{"role":"user","content":"hello"}]}""");
        assertThat(r.tools())
                .as("ordinary traffic must be unaffected by the flip, or every existing caller "
                        + "starts being filtered against a capability it never asked for")
                .isFalse();
    }

    @Test
    void anEmptyToolsArrayIsNotARequirement() {
        Requirements r = extract("""
                {"model":"m","messages":[{"role":"user","content":"hello"}],"tools":[]}""");
        assertThat(r.tools())
                .as("offering no tools is not the same as needing tool support - an empty array "
                        + "must not narrow the model universe")
                .isFalse();
    }

    @Test
    void structuredOutputStaysFalseBecauseItIsASeparateFeature() {
        Requirements r = extract("""
                {"model":"m","messages":[{"role":"user","content":"hi"}],
                 "response_format":{"type":"json_object"},
                 "tools":[{"type":"function","function":{"name":"f","parameters":{}}}]}""");

        assertThat(r.tools()).isTrue();
        assertThat(r.structuredOutput())
                .as("same shape, not yet done: since ruling R5 the DTO carries response_format only so "
                        + "the door refuses it with a 400 (RequestControlsTest); the extractor never sees "
                        + "one and structured output keeps its own capability and registry audit")
                .isFalse();
    }
}
