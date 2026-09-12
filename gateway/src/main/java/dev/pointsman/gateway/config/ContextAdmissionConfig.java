package dev.pointsman.gateway.config;

import dev.pointsman.gateway.routing.ContextAdmissionPolicy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Locale;

/**
 * {@code pointsman.context.admission-policy}, parsed ONCE into a bean (September 2026 review).
 *
 * <p>Two things read it - the candidate filter and the pipeline context that guards every fallback
 * hop - and a property parsed in two places is a property that can mean two things. Blank is the
 * enum's shipped default, so the default lives on the enum and nowhere else; a value that is not a
 * member refuses the boot naming the legal ones, the same discipline as
 * {@code pointsman.budget.failure-mode} and for the same reason: a context knob read the wrong way
 * admits requests the operator meant to refuse.
 */
@Configuration
public class ContextAdmissionConfig {

    @Bean
    public ContextAdmissionPolicy contextAdmissionPolicy(
            @Value("${pointsman.context.admission-policy:}") String configured) {
        return parse(configured);
    }

    public static ContextAdmissionPolicy parse(String configured) {
        if (configured == null || configured.isBlank()) {
            return ContextAdmissionPolicy.PROVIDER_COMPATIBLE;
        }
        try {
            return ContextAdmissionPolicy.valueOf(
                    configured.trim().toUpperCase(Locale.ROOT).replace('-', '_'));
        } catch (IllegalArgumentException notAMember) {
            throw new IllegalStateException("pointsman.context.admission-policy must be "
                    + "'provider-compatible' or 'reserve-output' (or absent for the default, "
                    + "'provider-compatible'); got '" + configured + "'.", notAMember);
        }
    }
}
