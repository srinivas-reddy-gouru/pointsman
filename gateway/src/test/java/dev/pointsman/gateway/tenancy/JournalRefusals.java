package dev.pointsman.gateway.tenancy;

/** Test-only: the exception a journal admission refusal surfaces as (its cause type is package-private). */
public final class JournalRefusals {
    private JournalRefusals() { }

    public static UsageJournal.JournalUnavailableException admissionRefused(String reason) {
        return new UsageJournal.JournalUnavailableException(new JournalEpochStore.AdmissionRefused(reason));
    }
}
