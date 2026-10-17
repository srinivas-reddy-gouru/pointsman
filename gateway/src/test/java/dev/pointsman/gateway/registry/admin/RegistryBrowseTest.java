package dev.pointsman.gateway.registry.admin;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.data.domain.PageRequest;
import static org.assertj.core.api.Assertions.*;

@DataJpaTest
@ActiveProfiles("test")
class RegistryBrowseTest {
    @Autowired RegistryModelRepository models;
    @Autowired RegistryProviderRepository providers;

    @Test void databasePagesSearchAndCountWithoutLosingTies() {
        var a = providers.saveAndFlush(new RegistryProvider("alpha", "openai_compatible"));
        var b = providers.saveAndFlush(new RegistryProvider("beta", "openai_compatible"));
        for (int i = 0; i < 61; i++) models.save(new RegistryModel(a.getId(), "model-" + String.format("%03d", i)));
        models.save(new RegistryModel(b.getId(), "model-000"));
        models.flush();
        assertThat(models.browse("", true, PageRequest.of(0, 25))).isEmpty();
        var enabled = models.findAll().getFirst(); enabled.setEnabled(true); models.saveAndFlush(enabled);
        assertThat(models.browse("", true, PageRequest.of(0, 25)).getTotalElements()).isEqualTo(1);
        assertThat(models.availableIds(java.util.List.of(enabled.getModelId(), "missing"))).containsExactly(enabled.getModelId());
        var first = models.browse("", false, PageRequest.of(0, 25));
        var second = models.browse("", false, PageRequest.of(1, 25));
        var last = models.browse("", false, PageRequest.of(2, 25));
        assertThat(first.getTotalElements()).isEqualTo(62);
        assertThat(first.getContent()).hasSize(25);
        assertThat(second.getContent()).hasSize(25).doesNotContainAnyElementsOf(first.getContent());
        assertThat(last.getContent()).hasSize(12);
        assertThat(models.browse("beta", false, PageRequest.of(0, 25)).getContent()).hasSize(1);
        assertThat(models.browse("model-060", false, PageRequest.of(0, 25)).getContent()).hasSize(1);
        assertThat(models.browse("%", false, PageRequest.of(0, 25))).isEmpty();
        assertThat(models.browse("_", false, PageRequest.of(0, 25))).isEmpty();
        var counts = models.countForProviders(java.util.List.of(a.getId()));
        assertThat(counts).hasSize(1);
        assertThat(counts.getFirst().getTotal()).isEqualTo(61);
        assertThat(providers.browse("compatible", PageRequest.of(1, 1)).getTotalElements()).isEqualTo(2);
        assertThat(providers.browse("beta", PageRequest.of(0, 25)).getContent()).containsExactly(b);
        assertThat(models.browse("", false, PageRequest.of(99, 25))).isEmpty();
    }

    @Test void invalidBoundsFailInsteadOfClampingAndSearchIsLiteral() {
        assertThatThrownBy(() -> RegistryPage.request(-1, 25, "")).hasMessageContaining("page");
        assertThatThrownBy(() -> RegistryPage.request(0, 101, "")).hasMessageContaining("size");
        assertThatThrownBy(() -> RegistryPage.request(0, 0, "")).hasMessageContaining("size");
        assertThatThrownBy(() -> RegistryPage.request(100001, 25, "")).hasMessageContaining("page");
        assertThatThrownBy(() -> RegistryPage.request(0, 25, "x".repeat(201))).hasMessageContaining("search");
        assertThat(RegistryPage.query("  MoDEL_%  ")).isEqualTo("model_%");
    }
}
