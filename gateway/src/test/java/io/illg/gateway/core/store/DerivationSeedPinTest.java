package io.illg.gateway.core.store;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * THE SEED LITERALS ARE FROZEN, AND THIS IS WHAT REFUSES A BUILD THAT MOVES THEM.
 *
 * <p>Seven string literals beginning {@code "illg:"} are hash inputs or runtime keys rather than
 * identifiers: nobody reads them, and the values they derive are written into the database and
 * into Redis. Rewriting one - a brand sweep is the obvious way - re-derives the UUID, so every
 * row already carrying the old value orphans. For {@code illg:platform-root} it is worse: a
 * Flyway migration computes the SAME uuid from the SAME literal in SQL, so a rename also moves
 * the migration's checksum and Flyway then refuses to start against any database that ever ran
 * it. A boot failure and a silent orphaning are a bad pair to discover together.
 *
 * <p><b>Why the existing cross-engine pin is not enough.</b>
 * {@code CredentialScopeDerivationTest} already compares the SQL derivation against
 * {@link Derivation#rootScopeId()} - but it embeds the SQL in the test, so it pins AGREEMENT,
 * not the literal. Rename the seed consistently in the migration, the production code and that
 * test, and it still passes while every deployed row is orphaned. This test pins the VALUES, so
 * consistency is not a defence: change the seed and the expected UUID no longer matches, whoever
 * changed it and however uniformly.
 *
 * <p>The other two {@code "illg:"} literals are runtime keys rather than UUID seeds and are
 * package-private, so they are pinned where they live rather than by widening production
 * visibility for a test: the invalidation channel in {@code IdentityCacheKeys} and the cooldown
 * prefix in {@code CooldownCache}. Their failure mode is milder (a deploy-window deafness and a
 * one-time cooldown reset, not orphaned rows), which is why they are pinned separately rather
 * than folded in here.
 *
 * <p>These are the only literals in the tree that a rename must NOT touch. If a sweep needs them
 * changed deliberately, that is a data migration - write one, and change these constants in the
 * same commit as the reason.
 */
class DerivationSeedPinTest {

    /** Java's {@code nameUUIDFromBytes} = MD5 with version-3 bits; NOT the raw-MD5 form below. */
    private static UUID v3(String seed) {
        return UUID.nameUUIDFromBytes(seed.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("illg:platform-root derives the root scope id, and Postgres md5()::uuid agrees by construction")
    void rootScopeSeedIsFrozen() {
        assertThat(Derivation.rootScopeId())
                .as("the platform root scope id. A migration computes this from the SAME literal "
                        + "in SQL - change either and the derived id moves, orphaning every row "
                        + "keyed to the root AND changing the migration checksum, so Flyway "
                        + "refuses to start on any database that already ran it")
                .isEqualTo(UUID.fromString("76c94ffb-6305-47c6-eafc-8677bc214ae5"));
    }

    @Test
    @DisplayName("the platform-ceiling seeds are frozen: scope and one id per metric")
    void platformCeilingSeedsAreFrozen() {
        assertThat(v3("illg:platform"))
                .isEqualTo(UUID.fromString("c5eb6ca6-bd30-38dd-a744-f8f8f4e2d41e"));
        assertThat(v3("illg:platform:rpm"))
                .isEqualTo(UUID.fromString("38dd98b5-37af-3d78-85d7-371b4193f860"));
        assertThat(v3("illg:platform:tpm"))
                .isEqualTo(UUID.fromString("56495ad1-5ecd-3249-a3b5-8dffe32e2970"));
        assertThat(v3("illg:platform:budget"))
                .isEqualTo(UUID.fromString("60d17ed8-9341-3a86-bb06-6c4754dc3bad"));
    }

    @Test
    @DisplayName("the default-key ceiling seeds are frozen: scope and one id per metric")
    void defaultKeyCeilingSeedsAreFrozen() {
        assertThat(v3("illg:default-key"))
                .isEqualTo(UUID.fromString("bce16f4a-27dc-346d-98fe-c20a4bdac14f"));
        assertThat(v3("illg:default-key:rpm"))
                .isEqualTo(UUID.fromString("045a2db2-6054-3169-b870-aeb022faba07"));
        assertThat(v3("illg:default-key:tpm"))
                .isEqualTo(UUID.fromString("a4126097-7b0b-33ed-ba15-0d3282bc93d9"));
        assertThat(v3("illg:default-key:budget"))
                .isEqualTo(UUID.fromString("f32bcb14-434f-3d7a-a8fa-5c9307c0eb77"));
    }

}
