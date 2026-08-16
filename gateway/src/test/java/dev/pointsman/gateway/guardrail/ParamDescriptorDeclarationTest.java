package dev.pointsman.gateway.guardrail;

import dev.pointsman.gateway.guardrail.detect.PresidioEngine;
import dev.pointsman.gateway.guardrail.detect.RegexEngine;
import dev.pointsman.gateway.guardrail.rules.MutatorRules;
import dev.pointsman.gateway.guardrail.rules.PiiProperties;
import dev.pointsman.gateway.guardrail.rules.PiiRule;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * UX-4a - class comes from the READ PATH, pinned on the exemplars: regex-replace declares BOTH
 * params boot (ctor-compiled - the audit's lying-controls-in-waiting, now declared truthfully);
 * pii is THE SPLIT RULE (the build prompt's stale valid-urls example, corrected against source):
 * live action/types always, plus the presidio engine's knobs - including the SECRET api-key with
 * live presence - only when that engine is actually wired.
 */
class ParamDescriptorDeclarationTest {

    @Test
    @DisplayName("regex-replace declares pattern AND replacement as BOOT - the read path is the class")
    void regexReplaceIsBootBoth() {
        var rule = new MutatorRules.RegexReplaceRule(
                new MutatorRules.RegexReplaceProperties(true, "enforce", "\\d+", "[N]"));
        assertThat(rule.paramDescriptors())
                .extracting(ParamDescriptor::name, ParamDescriptor::clazz)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("pattern", ParamDescriptor.Clazz.BOOT),
                        org.assertj.core.groups.Tuple.tuple("replacement", ParamDescriptor.Clazz.BOOT));
    }

    @Test
    @DisplayName("pii is the split rule: regex engine declares 2 live params; presidio adds the engine knobs incl. the secret with live presence")
    void piiSplitsByEngine() {
        PiiProperties props = new PiiProperties(false, "monitor", "redact", List.of("email"));

        var regexPii = new PiiRule(props, new RegexEngine());
        assertThat(regexPii.paramDescriptors()).extracting(ParamDescriptor::name)
                .containsExactly("action", "types");

        var presidio = new PresidioEngine((u, hn, hv, b, t) -> "[]", null,
                "https://presidio.local/analyze", "SENTINEL-UX4-PRESIDIO", null, 500);
        var presidioPii = new PiiRule(props, presidio);
        assertThat(presidioPii.paramDescriptors()).extracting(ParamDescriptor::name)
                .containsExactly("action", "types", "timeout-ms", "api-key",
                        "api-key-header", "extra-entities", "score-threshold-pct");
        ParamDescriptor apiKey = presidioPii.paramDescriptors().stream()
                .filter(d -> d.name().equals("api-key")).findFirst().orElseThrow();
        assertThat(apiKey.secret()).isTrue();
        assertThat(apiKey.present()).as("the rule computed live presence from its own boot value").isTrue();

        // and the types descriptor carries the GR-5 UNRULED direction trap, never collapsed to NONE
        assertThat(presidioPii.paramDescriptors().stream()
                .filter(d -> d.name().equals("types")).findFirst().orElseThrow().clamp())
                .isEqualTo(ParamDescriptor.Clamp.UNRULED);
    }
}
