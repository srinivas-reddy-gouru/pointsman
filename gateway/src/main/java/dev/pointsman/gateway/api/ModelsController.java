package dev.pointsman.gateway.api;

import dev.pointsman.gateway.api.dto.ModelInfo;
import dev.pointsman.gateway.api.dto.ModelListResponse;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.identity.ApiKeyAuthentication;
import dev.pointsman.gateway.identity.EffectiveAllowSet;
import dev.pointsman.gateway.identity.EffectiveAllowSetCalculator;
import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.CandidateResolver;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code GET /v1/models} — model discovery for THIS identity: the listing shows precisely the
 * effective allowed set A\*, computed by the SAME {@link EffectiveAllowSetCalculator} the request
 * pipeline uses (REQ-S2-08's one-function rule — the LiteLLM #26420 class, where the listing path
 * skipped a level the request path enforced, cannot exist because there is no second
 * implementation). Anonymous traffic (all-INHERIT chain) sees the serviceable catalog.
 *
 * <p>Alongside A\*'s concrete members: routing GROUPS whose expansion intersects A\* (names the
 * caller can actually use) and ALIASES whose target is in A\*. A model outside A\* is a 404 on
 * lookup — discovery never leaks the catalog's shape to a restricted key (D-S2-5 coarseness).
 */
@RestController
@RequestMapping("/v1")
public class ModelsController {

    private final ModelRegistry registry;
    private final EffectiveAllowSetCalculator calculator;
    private final RoutingProperties routing;
    private final CandidateResolver candidateResolver;

    public ModelsController(ModelRegistry registry, EffectiveAllowSetCalculator calculator,
                            RoutingProperties routing, CandidateResolver candidateResolver) {
        this.registry = registry;
        this.calculator = calculator;
        this.routing = routing;
        this.candidateResolver = candidateResolver;
    }

    private dev.pointsman.gateway.identity.CatalogAllowSetReader discovery;
    @org.springframework.beans.factory.annotation.Autowired
    void setDiscovery(dev.pointsman.gateway.identity.CatalogAllowSetReader discovery) { this.discovery=discovery; }
    private EffectiveAllowSet allowed(IdentityBundle chain,RegistrySnapshot snapshot) {
        return discovery==null?calculator.compute(chain,snapshot):discovery.read(chain,snapshot);
    }

    // ── Endpoints ──────────────────────────────────────────────────────────────

    /** List the model IDs THIS identity may use (= A\*), sorted alphabetically by ID. */
    @GetMapping("/models")
    public ModelListResponse listModels() {
        RegistrySnapshot snapshot = registry.snapshot();
        EffectiveAllowSet allowSet = allowed(currentChain(), snapshot);
        Map<String, List<String>> reverseAliases = reverseAliases(snapshot, allowSet);

        List<ModelInfo> result = new ArrayList<>();
        // 1. Concrete models — exactly A*'s members.
        for (String id : allowSet.modelIds()) {
            result.add(modelInfo(id, snapshot, reverseAliases.getOrDefault(id, List.of())));
        }
        // 2. Group names usable by this identity (expansion ∩ A* non-empty).
        routing.groups().keySet().stream().sorted().forEach(groupName -> {
            if (groupUsable(groupName, allowSet)) {
                result.add(groupInfo(groupName));
            }
        });
        // 3. Aliases whose target is in A* (still work; callers should migrate).
        snapshot.aliases().entrySet().stream()
                .filter(e -> allowSet.contains(e.getValue()))
                .sorted(Map.Entry.comparingByKey())
                .forEach(e -> result.add(aliasInfo(e.getKey(), e.getValue(), snapshot)));

        result.sort(Comparator.comparing(ModelInfo::id));
        return ModelListResponse.of(result);
    }

    /** Bounded discovery over the existing in-memory registry, with the same caller allow-set as /models.
     * Only page entries are projected. This is live browsing, not a snapshot export or a database query. */
    @GetMapping("/catalog/page")
    public CatalogPage catalogPage(
            @org.springframework.web.bind.annotation.RequestParam(defaultValue = "0") int page,
            @org.springframework.web.bind.annotation.RequestParam(defaultValue = "25") int size,
            @org.springframework.web.bind.annotation.RequestParam(defaultValue = "") String search,
            @org.springframework.web.bind.annotation.RequestParam(defaultValue = "all") String kind) {
        return catalogPageFor(currentChain(),page,size,search,kind);
    }

    /** Shared authorized projection for console configuration reads; the admin door supplies its checked scope. */
    public CatalogPage catalogPageFor(IdentityBundle chain,int page,int size,String search,String kind) {
        dev.pointsman.gateway.api.admin.AdminPaging.browse(page, size, search,
                org.springframework.data.domain.Sort.unsorted());
        if (!java.util.Set.of("all", "model", "group", "alias").contains(kind)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "kind must be all, model, group or alias");
        }
        RegistrySnapshot snapshot = registry.snapshot();
        EffectiveAllowSet allowed = allowed(chain, snapshot);
        String needle = search.trim().toLowerCase(java.util.Locale.ROOT);
        // Keep only identities while searching/sorting: no full-catalog DTO materialization.
        var ids = new java.util.TreeSet<String>();
        if (kind.equals("all") || kind.equals("model")) ids.addAll(allowed.modelIds());
        if (kind.equals("all") || kind.equals("group")) routing.groups().keySet().stream()
                .filter(id -> groupUsable(id, allowed)).forEach(ids::add);
        if (kind.equals("all") || kind.equals("alias")) snapshot.aliases().entrySet().stream()
                .filter(e -> allowed.contains(e.getValue())).map(Map.Entry::getKey).forEach(ids::add);
        var matches = ids.stream().filter(id -> {
            var entry = snapshot.models().get(id);
            return id.toLowerCase(java.util.Locale.ROOT).contains(needle)
                    || (entry != null && ((entry.family() != null
                    && entry.family().toLowerCase(java.util.Locale.ROOT).contains(needle))
                    || (entry.tags() != null && entry.tags().stream()
                    .anyMatch(t -> t.toLowerCase(java.util.Locale.ROOT).contains(needle)))));
        }).toList();
        var reverse = reverseAliases(snapshot, allowed);
        var items = matches.stream().skip((long) page * size).limit(size).map(id -> {
            String target = snapshot.aliases().get(id);
            if (target != null && allowed.contains(target)) return aliasInfo(id, target, snapshot);
            if (routing.groups().containsKey(id) && groupUsable(id, allowed)) return groupInfo(id);
            return modelInfo(id, snapshot, reverse.getOrDefault(id, List.of()));
        }).toList();
        return new CatalogPage(items, matches.size(), page, size);
    }

    public record CatalogPage(List<ModelInfo> items, long total, int page, int size) { }

    /** Query parameter supports model IDs containing slashes; identical authorization/refusal to the legacy detail. */
    @GetMapping("/catalog/entry")
    public ModelInfo catalogEntry(@org.springframework.web.bind.annotation.RequestParam String id) {
        if (id.isBlank() || id.length() > 255) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid model ID");
        return getModel(id);
    }

    /** Details for one ID this identity may use; 404 otherwise (never leaks the wider catalog). */
    @GetMapping("/models/{id}")
    public ModelInfo getModel(@PathVariable String id) {
        return modelFor(id,currentChain());
    }
    public ModelInfo modelFor(String id,IdentityBundle chain) {
        RegistrySnapshot snapshot = registry.snapshot();
        EffectiveAllowSet allowSet = allowed(chain, snapshot);

        return modelIn(id,snapshot,allowSet);
    }

    private ModelInfo modelIn(String id,RegistrySnapshot snapshot,EffectiveAllowSet allowSet) {
        String aliasTarget = snapshot.aliases().get(id);
        if (aliasTarget != null && allowSet.contains(aliasTarget)) {
            return aliasInfo(id, aliasTarget, snapshot);
        }
        if (routing.groups().containsKey(id) && groupUsable(id, allowSet)) {
            return groupInfo(id);
        }
        if (allowSet.contains(id)) {
            return modelInfo(id, snapshot, reverseAliases(snapshot, allowSet).getOrDefault(id, List.of()));
        }
        throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                "Model '" + id + "' is not available to this API key");
    }

    public List<ModelInfo> lookupFor(List<String> ids,IdentityBundle chain) {
        if(ids==null||ids.size()>1000||ids.stream().anyMatch(id->id==null||id.isBlank()||id.length()>255))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Provide at most 1000 model IDs");
        var snapshot=registry.snapshot(); var allowed=allowed(chain,snapshot);
        var found=new ArrayList<ModelInfo>();
        for(String id:ids.stream().distinct().toList()) {
            try { found.add(modelIn(id,snapshot,allowed)); }
            catch(ResponseStatusException ex) { if(ex.getStatusCode()!=HttpStatus.NOT_FOUND) throw ex; }
        }
        return found;
    }

    // ── helpers ────────────────────────────────────────────────────────────────

    /** The authenticated scope chain, or the all-INHERIT anonymous chain (REQ-S3-12). */
    private static IdentityBundle currentChain() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth instanceof ApiKeyAuthentication apiKeyAuth && apiKeyAuth.identity() != null) {
            return apiKeyAuth.identity();
        }
        return IdentityBundle.allInherit(null, true, IdentityBundle.Limits.NONE);
    }

    private boolean groupUsable(String groupName, EffectiveAllowSet allowSet) {
        return candidateResolver.resolve(groupName)
                .map(group -> group.candidates().stream().anyMatch(c -> allowSet.contains(c.model())))
                .orElse(false);
    }

    private ModelInfo modelInfo(String id, RegistrySnapshot snapshot, List<String> deprecatedAliases) {
        RegistrySnapshot.ModelEntry entry = snapshot.models().get(id);
        if (entry == null) {
            return new ModelInfo(id, "model", 0L, null, null, null, null, null, null, null, null,
                    deprecatedAliases.isEmpty() ? null : deprecatedAliases, null, null);
        }
        Map<String, Object> caps = entry.capabilities();
        BigDecimal cost = entry.inputPer1k();
        @SuppressWarnings("unchecked")
        List<String> modality = caps.get("modality") instanceof List<?> m ? (List<String>) m : null;
        @SuppressWarnings("unchecked")
        List<String> params = caps.get("params") instanceof List<?> p ? (List<String>) p : null;
        return new ModelInfo(
                id, "model", 0L, entry.provider(),
                entry.family() != null ? entry.family() : str(caps.get("family")),
                str(caps.get("tier")),
                cost,
                modality,
                entry.contextWindow(),
                params,
                entry.tags() == null || entry.tags().isEmpty() ? null : entry.tags(),
                deprecatedAliases.isEmpty() ? null : new ArrayList<>(deprecatedAliases),
                null, null);
    }

    private static ModelInfo groupInfo(String groupName) {
        return new ModelInfo(
                groupName, "model-group", 0L, "pointsman-gateway",
                null, null, null, null, null, null, null, null, null, null);
    }

    private ModelInfo aliasInfo(String aliasKey, String canonical, RegistrySnapshot snapshot) {
        RegistrySnapshot.ModelEntry target = snapshot.models().get(canonical);
        return new ModelInfo(
                aliasKey, "model", 0L, target == null ? null : target.provider(),
                null, null, null, null, null, null, null, null,
                Boolean.TRUE, canonical);
    }

    private Map<String, List<String>> reverseAliases(RegistrySnapshot snapshot,
                                                     EffectiveAllowSet allowSet) {
        Map<String, List<String>> reverse = new HashMap<>();
        snapshot.aliases().forEach((from, to) -> {
            if (allowSet.contains(to)) {
                reverse.computeIfAbsent(to, k -> new ArrayList<>()).add(from);
            }
        });
        reverse.values().forEach(java.util.Collections::sort);
        return reverse;
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
