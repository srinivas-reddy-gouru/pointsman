package dev.pointsman.gateway.registry.admin;

import dev.pointsman.gateway.registry.admin.RegistryImportService.ImportResult;
import dev.pointsman.gateway.registry.admin.RegistryImportService.PlanEntry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The boot-seed door (design §3.3): on {@link ApplicationReadyEvent} — after the context is
 * fully up, so the import's after-commit reload lands on a live registry — if
 * {@code pointsman.registry.seed-file} points at a canonical document AND the registry tables are
 * EMPTY, run THE import pipeline with {@code source=seed}. One-time by construction: any
 * existing row skips the seed with one log line. No sync, no drift, no LiteLLM #11623 class.
 *
 * <p><b>A bad seed file never bricks startup</b> (Phase-0 ruling): parse/plan errors log at
 * ERROR with the full plan messages and the gateway continues with an empty registry — the
 * {@code RegistrySeed} yaml-snapshot fallback (untouched) still keeps the data plane alive.
 */
@Component
public class SeedFileImporter {

    private static final Logger log = LoggerFactory.getLogger(SeedFileImporter.class);

    private final RegistryImportService imports;
    private final RegistryProviderRepository providers;
    private final RegistryModelRepository models;
    private final String seedFile;

    public SeedFileImporter(RegistryImportService imports,
                            RegistryProviderRepository providers,
                            RegistryModelRepository models,
                            @Value("${pointsman.registry.seed-file:}") String seedFile) {
        this.imports = imports;
        this.providers = providers;
        this.models = models;
        this.seedFile = seedFile;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        if (seedFile == null || seedFile.isBlank()) {
            return;
        }
        if (providers.count() > 0 || models.count() > 0) {
            log.info("registry non-empty; seed file skipped ({})", seedFile);
            return;
        }
        // M-6: N instances starting against an EMPTY registry all observed zero here and all
        // imported - duplicate-key violations, partial imports, and a plausible path into the
        // frozen-reload state of review finding 8.4. That is the ordinary shape of a Deployment
        // with three replicas and a fresh database, not an exotic race. One instance imports; the
        // others re-check INSIDE the lock and find the registry non-empty, which is the
        // BootstrapAdminSeeder pattern (check, then re-check immediately before writing) applied
        // to a write too large to make idempotent by a single existence probe.
        if (jobLock == null) {
            seed();   // hand-built fixtures: no lock, single instance
            return;
        }
        jobLock.runExclusively("registry-seed-import", this::seed);
    }

    /** M-6's lock; setter-injected so the hand-built fixtures keep their constructor. */
    private volatile dev.pointsman.gateway.config.SharedJobLock jobLock;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setJobLock(dev.pointsman.gateway.config.SharedJobLock jobLock) {
        this.jobLock = jobLock;
    }

    private void seed() {
        // The re-check that makes the lock worth taking: whoever waited for it must see the winner's
        // rows and stand down, or the lock would only have serialised the duplicate imports.
        if (providers.count() > 0 || models.count() > 0) {
            log.info("registry seeded by another instance; seed file skipped ({})", seedFile);
            return;
        }
        try {
            String raw = Files.readString(Path.of(seedFile));
            ImportResult result = imports.apply(imports.parse(raw), "seed");
            if (result.applied()) {
                log.info("seed import applied: {} created from {} ({} providers, {} models in file)",
                        result.plan().creates(), seedFile,
                        result.plan().entries().stream().filter(e -> "provider".equals(e.kind())).count(),
                        result.plan().entries().stream().filter(e -> "model".equals(e.kind())).count());
            } else {
                log.error("seed file {} rejected (all-or-nothing) — the gateway continues with an "
                        + "empty registry; fix the file or configure via the UI. Errors:", seedFile);
                result.plan().entries().stream()
                        .filter(e -> e.action() == RegistryImportService.Action.ERROR)
                        .forEach(e -> log.error("  seed {} '{}': {}", e.kind(), e.key(), e.message()));
            }
        } catch (Exception e) {
            log.error("seed file {} unusable — the gateway continues with an empty registry: {}",
                    seedFile, e.getMessage());
        }
    }
}
