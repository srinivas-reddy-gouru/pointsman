package dev.pointsman.gateway.quality;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.quality.adjudication.Adjudication;
import dev.pointsman.gateway.quality.adjudication.Adjudicator;
import dev.pointsman.gateway.quality.adjudication.EvaluationBatch;
import dev.pointsman.gateway.quality.adjudication.EvaluationSpec;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * E-2 (the real-gateway synthetic integration, review 40/43): its EXPECTED adjudications are computed by the real
 * {@link Adjudicator} on the frozen fixture ({@code load-test/e2/fixture.json}) and pinned here BEFORE any execution, so
 * the integration run is judged against values fixed in advance, never fitted afterwards. The fixture's thresholds are
 * synthetic and are not the application's quality contract.
 */
class E2FixtureAdjudicationTest {

    private static final Path FIXTURE = Path.of("../load-test/e2/fixture.json");
    private static final ObjectMapper JSON = new ObjectMapper();

    private static JsonNode fixture() throws Exception {
        return JSON.readTree(Files.readString(FIXTURE));
    }

    private static EvaluationBatch batch(JsonNode fx, EvaluationSpec spec, String dropTask) {
        List<EvaluationBatch.Row> rows = new ArrayList<>();
        List<EvaluationSpec.ModelRef> refs = new ArrayList<>();
        refs.add(spec.baseline());
        refs.addAll(spec.candidates());
        for (EvaluationSpec.ManifestTask t : spec.manifest().tasks()) {
            for (EvaluationSpec.ModelRef m : refs) {
                if (t.taskId().equals(dropTask) && m.model().equals("fake-cheap")) {
                    continue;
                }
                boolean ok = fx.path("answers").path(m.model()).path(t.taskId()).asBoolean();
                rows.add(new EvaluationBatch.Row(t.taskId(), t.group(), m.model(), m.modelVersion(),
                        ok ? "success" : "failure", false, null));
            }
        }
        return new EvaluationBatch(EvaluationBatch.SCHEMA, null, null, rows);
    }

    private static Map<String, String> verdicts(Adjudication a) {
        Map<String, String> out = new TreeMap<>();
        a.candidates().forEach((k, v) -> out.put(k, v.verdict().name()));
        return out;
    }

    private static Adjudication adjudicate(String name, String dropTask) throws Exception {
        JsonNode fx = fixture();
        EvaluationSpec spec = JSON.treeToValue(fx.path("specs").path(name), EvaluationSpec.class);
        assertThat(Adjudicator.validateSpec(spec)).as("spec %s registers", name).isEmpty();
        return Adjudicator.adjudicate(spec, "e2-spec-" + name, batch(fx, spec, dropTask), "e2-batch-" + name);
    }

    @Test
    void epochQQualifiesTheCheapCandidateInEveryGroup() throws Exception {
        Adjudication a = adjudicate("Q", null);
        assertThat(a.status()).isEqualTo(Adjudication.Status.ADJUDICATED);
        // frozen 8 Oct 2026 from this test's own run on fixture sha256 recorded in E2-PACKET.json
        assertThat(verdicts(a)).isEqualTo(Map.of("fake-cheap@fc-1", "QUALIFIED", "fake-strong@fs-1", "QUALIFIED"));
    }

    @Test
    void epochNQualifiesNoCandidate() throws Exception {
        Adjudication a = adjudicate("N", null);
        assertThat(a.status()).isEqualTo(Adjudication.Status.ADJUDICATED);
        assertThat(verdicts(a)).isEqualTo(Map.of("fake-cheap@fc-1", "INSUFFICIENT", "fake-strong@fs-1", "INSUFFICIENT"));
    }

    @Test
    void epochMWithOneRowMissingIsAStoredRefusalNamingThePair() throws Exception {
        Adjudication a = adjudicate("M", "m-s2-005");
        assertThat(a.status()).isEqualTo(Adjudication.Status.REFUSED);
        assertThat(a.refusal()).contains("1 expected (task, model) pair(s) are missing from the batch (first: m-s2-005/fake-cheap@fc-1)");
    }

    /** The driver judges the run against E2-EXPECTED.json; this pins that file to the real Adjudicator's output. */
    @Test
    void theDriversExpectationFileIsTheAdjudicatorsOutput() throws Exception {
        JsonNode want = JSON.readTree(Files.readString(Path.of("../load-test/e2/E2-EXPECTED.json")));
        assertThat(JSON.convertValue(want.path("Q"), Map.class)).isEqualTo(verdicts(adjudicate("Q", null)));
        assertThat(JSON.convertValue(want.path("N"), Map.class)).isEqualTo(verdicts(adjudicate("N", null)));
        assertThat(adjudicate("M", "m-s2-005").refusal()).contains(want.path("M_refusal").asText());
        // R is the resume / in-flight control: it must register (it is never adjudicated)
        JsonNode fx = fixture();
        EvaluationSpec r = JSON.treeToValue(fx.path("specs").path("R"), EvaluationSpec.class);
        assertThat(Adjudicator.validateSpec(r)).isEmpty();
    }

    @Test
    void printTheFrozenExpectations() throws Exception {
        for (String name : List.of("Q", "N")) {
            Adjudication a = adjudicate(name, null);
            System.out.println("E2-EXPECTED " + name + " status=" + a.status() + " verdicts=" + verdicts(a));
            a.candidates().forEach((k, v) -> System.out.println("E2-DETAIL " + name + " " + k + " " + v));
            System.out.println("E2-DETAIL " + name + " baseline " + a.baseline() + " alpha=" + a.alphaPerInterval());
        }
        Adjudication m = adjudicate("M", "m-s2-005");
        System.out.println("E2-EXPECTED M-missing-row status=" + m.status() + " refusal=" + m.refusal());
    }
}
