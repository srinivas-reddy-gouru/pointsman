package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.config.CatalogProperties.ModelMetadata;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The set of model names the gateway knows about — the substrate the {@link ModelResolver} matches
 * against. Assembled from the configured model groups, the pricing table, and the alias map, so it
 * needs no separate catalog file: anything an operator has configured <em>anywhere</em> is "known".
 *
 * <ul>
 *   <li><b>known names</b> — group names + group-candidate models + priced models + alias keys/targets;
 *       the exact "do we recognise this" check ({@link #isKnown}).</li>
 *   <li><b>known models</b> — concrete model ids only (no group names, no deprecated alias keys), held
 *       longest-first, for prefix/family resolution of versioned or suffixed ids
 *       ({@link #longestKnownPrefix}).</li>
 * </ul>
 *
 * <p>Since the model registry, the substrate is the {@link RegistrySnapshot} (DB truth, or the yaml
 * seed on cold boot) plus the yaml model GROUPS ({@link RoutingProperties} — groups are routing
 * config and stay yaml this phase). The derived view (known-name set, longest-first model list,
 * metadata) is cached per snapshot <em>instance</em> and rebuilt only when the registry swaps a new
 * snapshot in — per-request cost stays one reference compare, no DB, no lock (the plane invariant).
 */
@Component
public class ModelCatalog {

    private final ModelRegistry registry;
    private final RoutingProperties routing;
    private volatile CatalogView view;

    /** The precomputed view of ONE snapshot; racing rebuilds produce the same value, last write wins. */
    private record CatalogView(RegistrySnapshot source, Set<String> knownNames,
                               List<String> knownModelsByLengthDesc,
                               Map<String, ModelMetadata> metadataByModel) { }

    public ModelCatalog(ModelRegistry registry, RoutingProperties routing) {
        this.registry = registry;
        this.routing = routing;
    }

    private CatalogView view() {
        RegistrySnapshot snap = registry.snapshot();
        CatalogView v = view;
        if (v == null || v.source() != snap) {
            v = buildView(snap);
            view = v;
        }
        return v;
    }

    private CatalogView buildView(RegistrySnapshot snap) {
        Set<String> names = new LinkedHashSet<>();
        Set<String> models = new LinkedHashSet<>();
        Map<String, ModelMetadata> metadata = new HashMap<>();

        if (snap != null) {
            snap.models().forEach((id, entry) -> {
                names.add(id);
                models.add(id);
                ModelMetadata meta = metadataOf(entry);
                if (meta != null) {
                    metadata.put(id, meta);
                }
            });
            snap.aliases().forEach((from, to) -> {
                names.add(from);                            // the deprecated id is recognised…
                if (to != null) {
                    names.add(to);
                    models.add(to);                         // …and its canonical target is a real model
                }
            });
        }
        if (routing != null && routing.groups() != null) {
            routing.groups().forEach((groupName, group) -> {
                names.add(groupName);                       // a group name is itself a valid request target
                if (group != null && group.candidates() != null) {
                    group.candidates().forEach(c -> {
                        if (c.model() != null) {
                            names.add(c.model());
                            models.add(c.model());
                        }
                    });
                }
            });
        }
        return new CatalogView(snap, Set.copyOf(names),
                models.stream().sorted(Comparator.comparingInt(String::length).reversed()).toList(),
                Map.copyOf(metadata));
    }

    /**
     * Reconstructs the yaml-era metadata view from a snapshot entry. Family/tier/modality/params and
     * the blended cost ride {@code capabilities} (the seed packs them there; DB rows may set them the
     * same way); entries with none of it — e.g. pricing-only models — stay uncatalogued, preserving
     * the old "only explicit catalog entries are present" semantics.
     */
    @SuppressWarnings("unchecked")
    private static ModelMetadata metadataOf(RegistrySnapshot.ModelEntry entry) {
        Map<String, Object> caps = entry.capabilities();
        String family = (String) caps.get("family");
        String tier = (String) caps.get("tier");
        List<String> modality = caps.get("modality") instanceof List<?> m ? (List<String>) m : List.of();
        List<String> params = caps.get("params") instanceof List<?> pr ? (List<String>) pr : List.of();
        BigDecimal costPer1k = caps.get("cost_per_1k") instanceof String c ? new BigDecimal(c) : null;
        boolean catalogued = family != null || tier != null || costPer1k != null
                || !modality.isEmpty() || !params.isEmpty()
                || entry.contextWindow() != null || entry.maxInput() != null || !entry.tags().isEmpty();
        if (!catalogued) {
            return null;
        }
        return new ModelMetadata(entry.provider(), family, tier, costPer1k, modality,
                entry.contextWindow(), params, entry.tags(),
                entry.maxInput(), entry.contextOverflow());
    }

    /** Whether {@code name} is a recognised model id or group name (exact match). */
    public boolean isKnown(String name) {
        return name != null && view().knownNames().contains(name);
    }

    /** Concrete model IDs only (no group names, no deprecated alias keys), sorted alphabetically. */
    public List<String> concreteModelIds() {
        return view().knownModelsByLengthDesc().stream().sorted().toList();
    }

    /** Full catalog metadata map — keyed by model ID; only models with explicit catalog entries are present. */
    public Map<String, ModelMetadata> catalogMetadata() {
        return view().metadataByModel();
    }

    /** The operator-supplied metadata for {@code model} (modality, tier, cost, …), or empty if uncatalogued. */
    public Optional<ModelMetadata> metadata(String model) {
        return model == null ? Optional.empty() : Optional.ofNullable(view().metadataByModel().get(model));
    }

    /**
     * The closest known concrete model within {@code maxDistance} Levenshtein edits — used for typo
     * correction ({@code gpt-4o-minii} → {@code gpt-4o-mini}). When multiple candidates tie on distance
     * the longest-named model wins (more specific). Returns empty when no model is within range.
     *
     * <p>Guards: input must be ≥ 4 characters (anything shorter produces too many false positives), and
     * the length gap alone must not exceed {@code maxDistance} (the Levenshtein lower-bound).
     */
    public Optional<String> fuzzyMatch(String model, int maxDistance) {
        if (model == null || model.length() < 6) {
            return Optional.empty();
        }
        String bestMatch = null;
        int bestDistance = maxDistance + 1;    // exclusive upper bound; anything ≤ maxDistance is a candidate
        for (String known : view().knownModelsByLengthDesc()) {   // longest first → more-specific model wins ties
            int d = levenshtein(model, known, maxDistance);
            if (d < bestDistance) {
                bestDistance = d;
                bestMatch = known;
                if (d == 0) break;             // exact match is impossible (isKnown already ran), but guard anyway
            }
        }
        return Optional.ofNullable(bestMatch);
    }

    /**
     * Iterative, single-row Levenshtein distance with early exit. Returns {@code maxDistance + 1} as soon
     * as the running minimum exceeds the threshold, avoiding pointless work for clearly-unrelated names.
     */
    static int levenshtein(String a, String b, int maxDistance) {
        if (Math.abs(a.length() - b.length()) > maxDistance) return maxDistance + 1;
        int lb = b.length();
        int[] row = new int[lb + 1];
        for (int j = 0; j <= lb; j++) row[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            int prev = row[0];
            row[0] = i;
            int rowMin = i;
            for (int j = 1; j <= lb; j++) {
                int temp = row[j];
                row[j] = a.charAt(i - 1) == b.charAt(j - 1) ? prev
                        : 1 + Math.min(prev, Math.min(row[j], row[j - 1]));
                prev = temp;
                rowMin = Math.min(rowMin, row[j]);
            }
            if (rowMin > maxDistance) return maxDistance + 1;
        }
        return row[lb];
    }

    /**
     * The known concrete model that shares the longest common prefix with {@code model}, provided that
     * prefix is at least {@code minSharedLength} characters — used to route near-family inputs like
     * {@code gpt-4-mini-2024-07-18} to {@code gpt-4o-mini} when the full startsWith check fails.
     *
     * <p>When two models share the same prefix length, the longer (more specific) model wins because
     * {@link #knownModelsByLengthDesc} is iterated longest-first and the first winner is kept.
     *
     * <p>Guards: input must be at least {@code minSharedLength} characters; zero-length shared prefix
     * is never returned.
     */
    public Optional<String> longestCommonPrefixMatch(String model, int minSharedLength) {
        if (model == null || model.length() < minSharedLength) {
            return Optional.empty();
        }
        String bestMatch = null;
        int bestShared = minSharedLength - 1;           // must strictly beat this to qualify
        for (String known : view().knownModelsByLengthDesc()) {  // longest first → more-specific model wins ties
            int shared = commonPrefixLength(model, known);
            if (shared > bestShared) {
                bestShared = shared;
                bestMatch = known;
            }
        }
        return Optional.ofNullable(bestMatch);
    }

    /** Number of leading characters that {@code a} and {@code b} have in common. */
    static int commonPrefixLength(String a, String b) {
        int len = Math.min(a.length(), b.length());
        for (int i = 0; i < len; i++) {
            if (a.charAt(i) != b.charAt(i)) return i;
        }
        return len;
    }

    /**
     * The longest known concrete model that {@code model} is a <em>versioned variant</em> of — i.e. a
     * known model followed by a version-like suffix ({@code claude-haiku-4-5-6} → {@code claude-haiku-4-5},
     * {@code gpt-4o-2024-05-13} → {@code gpt-4o}). Empty when none applies.
     *
     * <p>A versioned suffix is a separator ({@code - . : _}) followed by a digit. This deliberately does
     * <b>not</b> match a <em>different</em> model in the same family: {@code gpt-4o-mini} is not a version
     * of {@code gpt-4o} ({@code -mini} is alphabetic), so it never resolves to {@code gpt-4o}. Pure typos
     * (e.g. {@code gpt-4o-minii}) are the fuzzy rung's job, not this one.
     */
    public Optional<String> longestKnownPrefix(String model) {
        if (model == null) {
            return Optional.empty();
        }
        for (String known : view().knownModelsByLengthDesc()) {
            if (model.length() > known.length() && model.startsWith(known) && versionBoundary(model, known.length())) {
                return Optional.of(known);
            }
        }
        return Optional.empty();
    }

    /** True when {@code model} continues, at {@code i}, with a separator then a digit (a version suffix). */
    private static boolean versionBoundary(String model, int i) {
        char sep = model.charAt(i);
        return (sep == '-' || sep == '.' || sep == ':' || sep == '_')
                && i + 1 < model.length() && Character.isDigit(model.charAt(i + 1));
    }
}
