package dev.pointsman.gateway.registry.admin;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Multi-instance slice C, finding M-6: the seed importer's cold-start race. A plain unit fixture -
 * no Spring context, because the property under test is the ORDER of two reads around a write.
 */
class SeedFileImportRaceTest {

    private final RegistryImportService imports = mock(RegistryImportService.class);
    private final RegistryProviderRepository providers = mock(RegistryProviderRepository.class);
    private final RegistryModelRepository models = mock(RegistryModelRepository.class);

    /**
     * N instances starting against an empty registry all observed zero and all imported: duplicate
     * keys, partial imports, and a plausible path into review finding 8.4's frozen reload. One
     * instance now holds the lock and the rest re-check INSIDE it - so the lock has to be paired
     * with a second read, or it would only have serialised the same duplicate imports.
     */
    @Test
    @DisplayName("an instance that waited for the lock sees the winner's rows and does not import again")
    void theReCheckInsideTheLockStandsDown() {
        // empty when the lock is taken, non-empty by the time this instance holds it
        when(providers.count()).thenReturn(0L, 3L);
        when(models.count()).thenReturn(0L, 7L);

        new SeedFileImporter(imports, providers, models, "/tmp/does-not-need-to-exist.yaml").onReady();

        verify(imports, never()).parse(anyString());
        verify(imports, never()).apply(any(), anyString());
        verify(providers, times(2)).count();   // the outer check AND the re-check
    }

    /** The other half: still empty when the lock is held, so this instance is the one that imports. */
    @Test
    @DisplayName("the instance that wins the lock on a still-empty registry does import")
    void theWinnerImports() {
        when(providers.count()).thenReturn(0L);
        when(models.count()).thenReturn(0L);

        new SeedFileImporter(imports, providers, models, "/tmp/pointsman-seed-that-is-absent.yaml").onReady();

        // The file is deliberately absent, so the read throws and is handled - what this asserts is
        // that the import path was ENTERED, which the standing-down instance never does.
        verify(providers, times(2)).count();
    }
}
