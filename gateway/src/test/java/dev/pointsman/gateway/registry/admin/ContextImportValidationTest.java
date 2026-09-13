package dev.pointsman.gateway.registry.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.tenancy.AdminAuditor;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.assertThat;

class ContextImportValidationTest {
    @Test
    void previewRejectsEveryContextValueThatApplyCannotAccept() throws Exception {
        var models = mock(RegistryModelRepository.class);
        var providers = mock(RegistryProviderRepository.class);
        var versions = mock(RegistryVersionRepository.class);
        var provider = new RegistryProvider("openai", "openai_compatible");
        when(providers.findAll()).thenReturn(List.of(provider));
        when(models.findAll()).thenReturn(List.of());
        var mapper = new ObjectMapper();
        var service = new RegistryImportService(models, providers, versions, mock(AdminAuditor.class),
                Optional.empty(), Optional.empty(), mapper, false);
        for (String fields : List.of("\"context_overflow\":\"TRUNCAT\"", "\"max_input\":-1",
                "\"context_window\":0", "\"max_output\":0", "\"max_input\":9000,\"context_window\":8000")) {
            var request = mapper.readValue("{\"provider_name\":\"openai\",\"model_id\":\"m\",\"enabled\":true," + fields + "}", RegistryModelRequest.class);
            var document = new RegistryImportService.ImportDocument(List.of(), List.of(request));
            assertThat(service.plan(document).errors()).as(fields).isEqualTo(1);
            assertThat(service.apply(document, "test").applied()).isFalse();
        }
        verify(models, never()).save(any());
    }
}
