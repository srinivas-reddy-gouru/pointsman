package io.illg.gateway.ratelimit;

/** Test-only bridge to {@link Admission}'s package-private factories (no final-class mocking). */
public final class AdmissionTestFactory {

    private AdmissionTestFactory() { }

    public static Admission allowedUnlimited() {
        return Admission.admitted(null, Long.MAX_VALUE, Long.MAX_VALUE);
    }
}
