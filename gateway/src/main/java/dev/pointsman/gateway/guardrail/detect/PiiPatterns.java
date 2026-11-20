package dev.pointsman.gateway.guardrail.detect;

import java.util.EnumSet;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Structured-PII detection/redaction by regex (+ Luhn for cards) — the right tool for well-formatted
 * entities, and exactly what Presidio runs underneath for these types. Unstructured PII (names,
 * locations) needs NER and is a v0.2 plugin.
 *
 * <p>{@link #redact} replaces each match with {@code [REDACTED_<TYPE>]}; {@link #detect} returns the
 * first type found (for block mode). Credit cards are only matched when the digit run passes Luhn.
 */
public final class PiiPatterns {

    public enum Type { EMAIL, SSN, CREDIT_CARD, PHONE }

    public static final Set<Type> DEFAULT_TYPES = EnumSet.of(Type.EMAIL, Type.SSN, Type.CREDIT_CARD);

    private static final Pattern EMAIL =
            Pattern.compile("\\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}\\b");
    private static final Pattern SSN =
            Pattern.compile("\\b\\d{3}-\\d{2}-\\d{4}\\b");
    // digit-boundary lookarounds (not \b) so a number starting with "(" — e.g. (555) 123-4567 — matches.
    private static final Pattern PHONE =
            Pattern.compile("(?<!\\d)(?:\\+?1[ .-]?)?(?:\\(\\d{3}\\)|\\d{3})[ .-]?\\d{3}[ .-]?\\d{4}(?!\\d)");
    // 13–19 digits possibly separated by single spaces/hyphens; validated with Luhn before redacting.
    private static final Pattern CREDIT_CARD =
            Pattern.compile("\\b(?:\\d[ -]?){12,18}\\d\\b");

    private PiiPatterns() { }

    /** GR-2: {@code count} = entities replaced — this method performs the replacements, so it
     *  knows. Feeds the counted {@code Redact} factories (Ruling G-B: disclosure needs a number). */
    public record RedactionResult(String text, boolean changed, int count) {
        /** Pre-GR-2 shape (unchanged text paths). */
        public RedactionResult(String text, boolean changed) {
            this(text, changed, 0);
        }
    }

    /** Parse a type token (case-insensitive, e.g. {@code "credit_card"}); unknown → empty. */
    public static Optional<Type> parseType(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        return switch (token.trim().toUpperCase(Locale.ROOT).replace('-', '_')) {
            case "EMAIL" -> Optional.of(Type.EMAIL);
            case "SSN", "US_SSN" -> Optional.of(Type.SSN);
            case "CREDIT_CARD", "CC", "CARD" -> Optional.of(Type.CREDIT_CARD);
            case "PHONE", "PHONE_NUMBER" -> Optional.of(Type.PHONE);
            default -> Optional.empty();
        };
    }

    /** First PII type found in {@code text} among {@code types}, or empty. */
    public static Optional<Type> detect(String text, Set<Type> types) {
        if (text == null || text.isEmpty()) {
            return Optional.empty();
        }
        if (types.contains(Type.EMAIL) && EMAIL.matcher(text).find()) {
            return Optional.of(Type.EMAIL);
        }
        if (types.contains(Type.SSN) && SSN.matcher(text).find()) {
            return Optional.of(Type.SSN);
        }
        if (types.contains(Type.PHONE) && PHONE.matcher(text).find()) {
            return Optional.of(Type.PHONE);
        }
        if (types.contains(Type.CREDIT_CARD) && findValidCard(text)) {
            return Optional.of(Type.CREDIT_CARD);
        }
        return Optional.empty();
    }

    /** Replace every PII match among {@code types} with a {@code [REDACTED_*]} placeholder,
     *  counting the replacements (GR-2 — the count feeds the caller-visible disclosure). */
    public static RedactionResult redact(String text, Set<Type> types) {
        if (text == null || text.isEmpty()) {
            return new RedactionResult(text, false, 0);
        }
        String result = text;
        int count = 0;
        if (types.contains(Type.EMAIL)) {
            count += (int) EMAIL.matcher(result).results().count();
            result = EMAIL.matcher(result).replaceAll("[REDACTED_EMAIL]");
        }
        if (types.contains(Type.SSN)) {
            count += (int) SSN.matcher(result).results().count();
            result = SSN.matcher(result).replaceAll("[REDACTED_SSN]");
        }
        if (types.contains(Type.PHONE)) {
            count += (int) PHONE.matcher(result).results().count();
            result = PHONE.matcher(result).replaceAll("[REDACTED_PHONE]");
        }
        if (types.contains(Type.CREDIT_CARD)) {
            CardRedaction cards = redactCards(result);
            result = cards.text();
            count += cards.count();
        }
        return new RedactionResult(result, !result.equals(text), count);
    }

    private static boolean findValidCard(String text) {
        Matcher m = CREDIT_CARD.matcher(text);
        while (m.find()) {
            if (Luhn.isValid(m.group())) {
                return true;
            }
        }
        return false;
    }

    private record CardRedaction(String text, int count) { }

    private static CardRedaction redactCards(String text) {
        Matcher m = CREDIT_CARD.matcher(text);
        StringBuilder sb = new StringBuilder();
        int count = 0;
        while (m.find()) {
            boolean valid = Luhn.isValid(m.group());
            m.appendReplacement(sb, valid ? "[REDACTED_CREDIT_CARD]" : Matcher.quoteReplacement(m.group()));
            if (valid) {
                count++;
            }
        }
        m.appendTail(sb);
        return new CardRedaction(sb.toString(), count);
    }
}
