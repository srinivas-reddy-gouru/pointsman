package dev.pointsman.gateway.docs;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * TURNS {@code docker/.env.example} INTO {@code docs/reference/configuration.md}.
 *
 * <p>The reference is GENERATED because the alternative has already failed here. A hand-written
 * settings page is a second enumeration of the same list, and two enumerations of one list
 * diverge - the exact defect the configuration slice was built to remove, reintroduced one layer
 * out. So the page has no independent content: every heading, every key and every word of prose
 * is lifted from the file an operator actually edits.
 *
 * <p>{@code EnvExampleCoverageTest} already fails the build when a {@code @Value} key exists with
 * no line in {@code .env.example}, and {@code ConfigReferenceTest} fails when the generated page
 * and the file disagree. Between them a new setting cannot reach a release undocumented, and the
 * page cannot drift from the file.
 */
public final class ConfigReferenceGenerator {

    private ConfigReferenceGenerator() {
    }

    private record Setting(String name, String value, boolean required) { }

    /**
     * The value that marks a CONDITIONALLY required setting in {@code .env.example}: one the
     * gateway refuses to start without once the feature it belongs to is selected, and ignores
     * otherwise. Such a setting cannot be an uncommented line (that would inject an empty value
     * into every deployment, selected or not) and cannot carry a placeholder like {@code 0} (the
     * page would then say "defaults to 0" about the one value guaranteed to fail the boot - which
     * is exactly what it said about the hosted embedder's window until 2026-09-10). So the file
     * declares it, and this page renders the declaration rather than guessing.
     */
    static final String REQUIRED_MARKER = "<required>";

    private record Block(List<String> prose, List<Setting> settings) { }

    public static String generate(Path envExample) throws IOException {
        StringBuilder out = new StringBuilder(header());
        appendBody(out, envExample);
        return withSingleFinalNewline(out);
    }

    /**
     * The whole page: the gateway's file, then the learner's. Two files on purpose - the learner
     * is unauthenticated and must never hold the gateway's secrets, so it has its own env file -
     * and one page on purpose, so an operator has one place to read every setting the stack has.
     */
    public static String generate(Path envExample, Path learnerEnvExample) throws IOException {
        StringBuilder out = new StringBuilder(header());
        appendBody(out, envExample);
        out.append(learnerHeader());
        appendBody(out, learnerEnvExample);
        return withSingleFinalNewline(out);
    }

    private static void appendBody(StringBuilder out, Path file) throws IOException {
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        List<String> prose = new ArrayList<>();
        List<Setting> settings = new ArrayList<>();
        List<Block> blocks = new ArrayList<>();

        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).trim();

            if (isBanner(line)) {
                flush(out, blocks, prose, settings);
                prose.clear();
                settings.clear();
                if (i + 2 < lines.size() && isTitle(lines.get(i + 1))
                        && isBanner(lines.get(i + 2).trim())) {
                    out.append("## ").append(lines.get(i + 1).trim().substring(1).trim())
                            .append("\n\n");
                    i += 2;
                }
                continue;
            }
            if (line.isEmpty()) {
                if (!settings.isEmpty()) {
                    blocks.add(new Block(List.copyOf(prose), List.copyOf(settings)));
                    prose.clear();
                    settings.clear();
                }
                continue;
            }
            Setting setting = parseSetting(line);
            if (setting != null) {
                settings.add(setting);
                continue;
            }
            if (line.startsWith("#")) {
                if (!settings.isEmpty()) {
                    blocks.add(new Block(List.copyOf(prose), List.copyOf(settings)));
                    prose.clear();
                    settings.clear();
                }
                String text = line.substring(1).trim();
                if (!text.isEmpty()) {
                    prose.add(text);
                }
            }
        }
        flush(out, blocks, prose, settings);
    }

    private static String learnerHeader() {
        return "\n---\n\n# The learner (policy-service)\n\n"
                + "<!-- GENERATED FROM docker/learner.env.example - the same discipline as above. -->\n\n"
                + "**Every setting the bandit learner reads, with its shipped default.** Generated from\n"
                + "`docker/learner.env.example`, a SEPARATE file from the gateway's: the learner has no\n"
                + "authentication and must never hold the gateway's provider keys, so its environment\n"
                + "comes from its own file (`docker/learner.env`). Typed and validated at startup; a\n"
                + "value outside its range refuses the boot with the field named.\n\n";
    }

    private static boolean isBanner(String line) {
        return line.startsWith("# ---") || line.startsWith("# ===");
    }

    private static boolean isTitle(String line) {
        String t = line.trim();
        return t.startsWith("# ") && !isBanner(t) && t.length() > 2
                && Character.isUpperCase(t.charAt(2));
    }

    /**
     * A setting line, or null for prose.
     *
     * <p>AT MOST ONE SPACE after the hash, deliberately. The file indents example settings inside
     * explanatory prose ({@code #   OPENAI_API_KEY=dummy-key} sits inside the paragraph explaining
     * placeholders), and a looser match reported those as real settings - which put OPENAI_API_KEY
     * in the page twice, once with an invented default of "dummy-key".
     */
    private static Setting parseSetting(String line) {
        if (!line.matches("^#?[A-Z][A-Z0-9_]*=.*") && !line.matches("^# [A-Z][A-Z0-9_]*=.*")) {
            return null;
        }
        boolean commented = line.startsWith("#");
        String body = commented ? line.substring(1).trim() : line;
        int eq = body.indexOf('=');
        String name = body.substring(0, eq);
        return new Setting(name, body.substring(eq + 1), !commented);
    }

    private static void flush(StringBuilder out, List<Block> blocks,
                              List<String> prose, List<Setting> settings) {
        if (!settings.isEmpty()) {
            blocks.add(new Block(List.copyOf(prose), List.copyOf(settings)));
        }
        for (Block block : blocks) {
            if (!block.prose().isEmpty()) {
                // An indented KEY=value inside a paragraph is an EXAMPLE, not a setting (see
                // parseSetting). Joined bare it reads as stray text mid-sentence, so it keeps its
                // shape as inline code.
                List<String> prosed = new ArrayList<>(block.prose().size());
                for (String line : block.prose()) {
                    prosed.add(line.matches("[A-Z][A-Z0-9_]*=\\S*") ? "`" + line + "`" : line);
                }
                out.append(String.join(" ", prosed)).append("\n\n");
            }
            for (Setting s : block.settings()) {
                out.append("- `").append(s.name()).append('`');
                // "You supply this" is what an uncommented line MEANS in that file. Whether the
                // gateway refuses to boot without it is a different property, stated by the prose
                // above each block - so it is not asserted here, where it would be a guess.
                if (s.required() && s.value().isEmpty()) {
                    out.append(" - no default; you supply this.");
                } else if (s.required()) {
                    out.append(" - shipped as `").append(s.value()).append("`.");
                } else if (REQUIRED_MARKER.equals(s.value())) {
                    out.append(" - no default; required once the feature above is selected, and the "
                            + "gateway refuses to start without it. Ignored otherwise.");
                } else if (s.value().isEmpty()) {
                    out.append(" - defaults to empty.");
                } else {
                    out.append(" - defaults to `").append(s.value()).append("`.");
                }
                out.append('\n');
            }
            out.append('\n');
        }
        blocks.clear();
    }

    /** Markdown files end with one newline; the final rendered block already supplies it. */
    private static String withSingleFinalNewline(StringBuilder out) {
        int end = out.length();
        if (end >= 2 && out.charAt(end - 1) == '\n' && out.charAt(end - 2) == '\n') {
            out.setLength(end - 1);
        }
        return out.toString();
    }

    private static String header() {
        return "# Configuration reference\n\n"
                + "For feature ownership, bound types, database settings and dashboard edit/read/deployment scope, see [Dashboard configuration ownership](dashboard-configuration.md).\n\n"
                + "<!-- GENERATED FROM docker/.env.example - DO NOT EDIT BY HAND.\n"
                + "     Regenerate: ./mvnw test -Dtest=ConfigReferenceTest -Dpointsman.docs.write=true\n"
                + "     Guarded by ConfigReferenceTest, which fails the build when this page and\n"
                + "     the file disagree. -->\n\n"
                + "**Every setting the gateway binds with `@Value`, with its shipped default** (the\n"
                + "learner's follow, from its own file, at the end of the page). This page is\n"
                + "generated from `docker/.env.example`, the file you actually edit, so the two\n"
                + "cannot drift apart. If a `@Value` setting is missing here it is missing there too,\n"
                + "and `EnvExampleCoverageTest` fails the build for exactly that.\n\n"
                + "**What is NOT on this page.** Settings bound through `@ConfigurationProperties`\n"
                + "types, and the few the code reads straight from the `Environment`, are not\n"
                + "enumerated here: the coverage test does not see them, so this page cannot promise\n"
                + "them. Their defaults live on the types themselves; most also have a line and a\n"
                + "comment in `gateway/src/main/resources/application.yml`, and some have only the\n"
                + "type. Until they are generated from those types, there is no complete reference\n"
                + "for them, and this page does not pretend to be one.\n\n"
                + "**How to read a default.** A setting shown with a default is already set to that\n"
                + "value, and you only need a line in your `.env` to change it. A setting marked\n"
                + "required has no default on purpose: the gateway refuses to start rather than\n"
                + "inventing one, because a quiet default for the key-hash pepper or the key\n"
                + "environment would be worse than a startup error. A setting marked required\n"
                + "once a feature is selected is the same refusal, scoped: leave it alone unless\n"
                + "you turn that feature on, and then it has to be set.\n\n"
                + "**Where defaults actually live.** In Java, at the `@Value` site or on the\n"
                + "`@ConfigurationProperties` type. This page and `.env.example` both restate them,\n"
                + "which is why the restatement is generated and tested rather than typed.\n\n";
    }
}
