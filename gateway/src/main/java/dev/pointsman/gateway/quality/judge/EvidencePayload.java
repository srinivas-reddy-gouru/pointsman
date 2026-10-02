package dev.pointsman.gateway.quality.judge;

import dev.pointsman.gateway.api.dto.ChatMessage;

import java.util.List;

/**
 * The bounded, privacy-controlled material a judge may read - replacing the old {@code JudgeScorer.score(model,
 * taskType)} seam, which could not see the answer at all. Built only when the operator enabled payload consent.
 *
 * <p>What is captured: the USER turns and the served ANSWER, plus an optional trusted reference the application
 * supplied. System and developer messages and tool definitions are NOT captured (they routinely carry instructions,
 * credentials or internal policy). Every field is truncated to the configured character bound and stripped of
 * control characters. Held in memory for the audit job only; never persisted, never logged.
 */
public record EvidencePayload(String decisionId, String servedModel, String rubricId, String rubricVersion,
                              String userText, String answerText, String reference, boolean truncated) {

    public static EvidencePayload capture(String decisionId, String servedModel, String rubricId, String rubricVersion,
                                          List<ChatMessage> messages, String answer, String reference, int maxChars) {
        StringBuilder user = new StringBuilder();
        if (messages != null) {
            for (ChatMessage m : messages) {
                if (m != null && "user".equals(m.role()) && m.content() != null) {
                    if (!user.isEmpty()) user.append("\n---\n");
                    user.append(m.content());
                }
            }
        }
        boolean[] cut = {false};
        String u = bound(user.toString(), maxChars, cut);
        String a = bound(answer, maxChars, cut);
        String r = reference == null ? null : bound(reference, maxChars, cut);
        return new EvidencePayload(decisionId, servedModel, rubricId, rubricVersion, u, a, r, cut[0]);
    }

    static String bound(String s, int max, boolean[] cut) {
        if (s == null) {
            return "";
        }
        String clean = s.codePoints().filter(c -> c == '\n' || c == '\t' || !Character.isISOControl(c))
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
        if (clean.length() > max) {
            cut[0] = true;
            return clean.substring(0, max);
        }
        return clean;
    }
}
