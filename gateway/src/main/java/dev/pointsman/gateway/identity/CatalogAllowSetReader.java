package dev.pointsman.gateway.identity;

import dev.pointsman.gateway.registry.RegistrySnapshot;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** Read-only discovery projection of admission's existing tree/legacy switch. Shares composition and post-processing;
 * never invokes admission, metrics for live requests, budget checks, or a provider. */
@Service
public class CatalogAllowSetReader {
    private final EffectiveAllowSetCalculator calculator;
    private final AllowSetShadow tree;
    private final boolean treeDecides;
    public CatalogAllowSetReader(EffectiveAllowSetCalculator calculator,AllowSetShadow tree,
            @Value("${pointsman.datapath.tree.enabled:false}") boolean treeDecides) {
        this.calculator=calculator;this.tree=tree;this.treeDecides=treeDecides;
    }
    public EffectiveAllowSet read(IdentityBundle chain,RegistrySnapshot snapshot) {
        if (!treeDecides) return calculator.compute(chain,snapshot);
        try {
            var path=chain.resolvedPath()!=null?chain.resolvedPath():dev.pointsman.gateway.core.shadow.ScopePathShadow.derive(chain.appId(),chain.orgId()).path();
            if(path==null) return calculator.compute(chain,snapshot);
            var composition=tree.compose(chain,path);
            if(composition.hasGap()) return calculator.compute(chain,snapshot);
            boolean inherits=chain.successorInheritsAllowlist()!=null?chain.successorInheritsAllowlist():calculator.successorInheritsDefault();
            var effective=composition.effective();
            return calculator.computeFromRaw(effective.unrestricted()?null:effective.value(),
                    effective.unrestricted()?java.util.Set.of():java.util.Set.of("tree"),snapshot,inherits);
        } catch(RuntimeException ex) {
            // The existing request path degrades on a projection read failure in the same way.
            return calculator.compute(chain,snapshot);
        }
    }
}
