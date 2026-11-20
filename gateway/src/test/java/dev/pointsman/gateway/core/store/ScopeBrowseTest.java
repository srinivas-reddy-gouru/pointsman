package dev.pointsman.gateway.core.store;

import dev.pointsman.gateway.core.scope.ScopeRef;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import java.time.Instant;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import static org.assertj.core.api.Assertions.*;

@DataJpaTest
@Import(CoreStore.class)
@ActiveProfiles("test")
class ScopeBrowseTest {
    @Autowired CoreStore store;
    @Test void pagesLargeSiblingSetsAndFindsADeepLeafWithoutUnrelatedSubtrees() {
        var root = store.createRoot("root", "root", null, Instant.now());
        var tenant = store.createScope(root.id(), ScopeRef.Kind.TENANT, "tenant", "tenant", null, Instant.now());
        var other = store.createScope(root.id(), ScopeRef.Kind.TENANT, "other", "other", null, Instant.now());
        for (int i=0; i<61; i++) store.createScope(tenant.id(), ScopeRef.Kind.GROUP, "same", "child-"+i, null, Instant.now());
        var child = store.createScope(tenant.id(), ScopeRef.Kind.GROUP, "deep", "deep", null, Instant.now());
        var leaf = store.createScope(child.id(), ScopeRef.Kind.GROUP, "Unicode_日本_%", "leaf", null, Instant.now());
        store.createScope(other.id(), ScopeRef.Kind.GROUP, "Unicode_日本_%", "foreign", null, Instant.now());
        var request = PageRequest.of(0,25, Sort.by("name","id"));
        var first = store.browseScopes(tenant.id(), "", request, false);
        var second = store.browseScopes(tenant.id(), "", request.withPage(1), false);
        assertThat(first.getTotalElements()).isEqualTo(62);
        assertThat(second.getContent()).hasSize(25).doesNotContainAnyElementsOf(first.getContent());
        assertThat(store.browseScopes(tenant.id(), "日本_%", request, true).getContent()).extracting(CoreStore.ScopeDetails::id).containsExactly(leaf.id());
        assertThat(store.scopePathDetails(leaf.id())).extracting(CoreStore.ScopeDetails::id).containsExactly(root.id(),tenant.id(),child.id(),leaf.id());
        assertThat(store.browseScopes(tenant.id(), "missing", request, true)).isEmpty();
    }
}
