package io.illg.gateway.config;

import io.illg.gateway.tenancy.AuthProperties.DefaultKey;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The anonymous-mode-is-unlimited predicate behind the startup WARN (the freebie from the hardening slice). */
class SecurityConfigTest {

    @Test
    void unlimitedWhenKeylessAllowedAndNoDefaultKeyAtAll() {
        assertThat(SecurityConfig.anonymousModeIsUnlimited(false, null)).isTrue();
    }

    @Test
    void unlimitedWhenDefaultKeyCarriesNoCaps() {
        assertThat(SecurityConfig.anonymousModeIsUnlimited(false,
                new DefaultKey(null, null, null, null, List.of()))).isTrue();
    }

    @Test
    void notUnlimitedWhenAnyCapIsConfigured() {
        assertThat(SecurityConfig.anonymousModeIsUnlimited(false,
                new DefaultKey(new BigDecimal("5.00"), null, null, null, null))).isFalse();   // budget
        assertThat(SecurityConfig.anonymousModeIsUnlimited(false,
                new DefaultKey(null, null, 100, null, null))).isFalse();                      // rpm
        assertThat(SecurityConfig.anonymousModeIsUnlimited(false,
                new DefaultKey(null, null, null, 10_000, null))).isFalse();                   // tpm
        assertThat(SecurityConfig.anonymousModeIsUnlimited(false,
                new DefaultKey(null, null, null, null, List.of("gpt-4o-mini")))).isFalse();   // allow-list
    }

    @Test
    void neverUnlimitedWhenKeysAreRequired() {
        assertThat(SecurityConfig.anonymousModeIsUnlimited(true, null)).isFalse();
    }
}
