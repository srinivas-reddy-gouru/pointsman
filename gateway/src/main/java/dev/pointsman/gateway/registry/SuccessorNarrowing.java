package dev.pointsman.gateway.registry;

import dev.pointsman.gateway.registry.CapabilityVector.Feature;
import dev.pointsman.gateway.registry.CapabilityVector.Modality;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * N-2a — the model-vs-model capability delta: what a RETIRED model claimed that its successor
 * lacks. This is the ONE derivation behind every "successor narrows: …" warning — the read view,
 * the write-response courtesy, and the import plan all call here, so the warning is identical no
 * matter which door created the edge (direct API, import pipeline, or boot seed — the seed rides
 * the import pipeline). Never reimplement this per consumption point.
 *
 * <p>Purity: a function of the two vectors only — no I/O, no clock, no registry access. That is
 * what makes it provenance-independent by construction.
 *
 * <h2>The comparison semantics (N-2 Phase-0 Q1 + the window ruling — settled)</h2>
 * Warn on the complement of coverage, naming each specific loss; stay SILENT on equal-or-superset
 * (a warning that cries wolf trains operators to click through the real one):
 * <ul>
 *   <li><b>Positive claims</b> — retired-has → successor-must-have: input/output modalities and
 *       positive features ({@code SERVICE_TIERS} included — passthrough, but losing it changes
 *       request handling).</li>
 *   <li><b>{@code TEXT} is excluded entirely</b> — implicit on every chat model (and
 *       {@link CapabilityVector#parse} injects it unconditionally); requirements never demand it.</li>
 *   <li><b>{@code STREAMING} is excluded from the positive set</b> — D-REG-3: absent = capable
 *       (streaming is a gateway transport property). A successor that merely drops an explicit
 *       {@code STREAMING} declaration still streams; warning would be the cry-wolf failure. The
 *       ONLY honest streaming loss is the negative claim below.</li>
 *   <li><b>{@code NO_STREAMING} is a negative/absence claim — inverted, handled explicitly:</b>
 *       successor ADDS it (retired lacked it) → streaming is genuinely lost → warn; successor
 *       DROPS the retired model's → widens → silent. A naive feature-set ⊇ gets both backwards.</li>
 *   <li><b>Windows</b> — compared only against DECLARED claims (a null makes no claim): both
 *       declared and successor lower → warn with the values; retired declared and successor null →
 *       warn as a DROPPED GUARANTEE (distinct wording — the claim vanished, it didn't shrink);
 *       retired null → silent.</li>
 * </ul>
 *
 * <p>Warning order is deterministic (enum declaration order, then max_input before max_output) —
 * a stable wire for tests and diffs.
 */
public final class SuccessorNarrowing {

    private SuccessorNarrowing() { }

    /** The narrowing warnings for a retired→successor edge; empty ⇔ the successor fully covers. */
    public static List<String> derive(CapabilityVector retired, CapabilityVector successor) {
        List<String> out = new ArrayList<>();

        for (Modality m : Modality.values()) {
            if (m != Modality.TEXT && retired.input().contains(m) && !successor.input().contains(m)) {
                out.add("successor lacks input modality '" + lower(m.name()) + "'");
            }
        }
        for (Modality m : Modality.values()) {
            if (m != Modality.TEXT && retired.output().contains(m) && !successor.output().contains(m)) {
                out.add("successor lacks output modality '" + lower(m.name()) + "'");
            }
        }
        for (Feature f : Feature.values()) {
            if (f == Feature.NO_STREAMING || f == Feature.STREAMING) {
                continue;   // the two streaming claims are handled by the explicit rule below
            }
            if (retired.features().contains(f) && !successor.features().contains(f)) {
                out.add("successor lacks feature '" + lower(f.name()) + "'");
            }
        }
        if (successor.features().contains(Feature.NO_STREAMING)
                && !retired.features().contains(Feature.NO_STREAMING)) {
            out.add("streaming lost (successor declares no_streaming)");
        }

        window(out, "max_input", retired.maxInput(), successor.maxInput());
        window(out, "max_output", retired.maxOutput(), successor.maxOutput());
        return out;
    }

    private static void window(List<String> out, String name, Integer retired, Integer successor) {
        if (retired == null) {
            return;                       // no claim to lose
        }
        if (successor == null) {
            out.add(name + " guarantee dropped (was " + retired + ")");
        } else if (successor < retired) {
            out.add(name + " narrowed: " + retired + " → " + successor);
        }
    }

    private static String lower(String enumName) {
        return enumName.toLowerCase(Locale.ROOT);
    }
}
