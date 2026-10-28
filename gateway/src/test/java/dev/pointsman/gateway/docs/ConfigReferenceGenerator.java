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
        return """

                ---

                # The learner (policy-service)

                <!-- GENERATED FROM docker/learner.env.example -->

                The learner reads `docker/learner.env`, separately from gateway configuration. Keep it on a private network and do not give it gateway provider keys: it has no authentication boundary of its own. Settings are typed and validated at startup; an out-of-range value refuses startup with the field named.

                """;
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
        return """
                # Configuration reference

                Configure gateway environment values in `docker/.env`. Learner settings use the separate `docker/learner.env` file and appear at the end of this page.

                <!-- GENERATED FROM docker/.env.example - DO NOT EDIT BY HAND.
                     Regenerate: ./mvnw test -Dtest=ConfigReferenceTest -Dpointsman.docs.write=true
                     Guarded by ConfigReferenceTest. -->

                ## Reading this reference

                Each setting lists its declared value and the conditions under which it is required.

                | Declaration | What to do |
                |---|---|
                | Defaults to a value | Omit it to use that default; add an environment entry to override it |
                | No default; you supply this | Supply the value according to the requirement described with the setting |
                | Required once a feature is selected | Supply it when enabling that feature; it is ignored otherwise |
                | Shipped as a value | The example environment file explicitly sets that value |

                **Coverage:** this generated catalog covers `docker/.env.example` and the learner environment example. It is not a complete inventory of every Spring property. Settings bound through configuration types or read directly from the environment may be documented in feature guides instead.

                For scopes, activation and dashboard editability, use [configuration ownership](dashboard-configuration.md). For a setup workflow, use [configure Pointsman](../how-to/configure-pointsman.md).

                """;
    }
}
