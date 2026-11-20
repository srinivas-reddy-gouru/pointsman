package dev.pointsman.gateway.api;

import dev.pointsman.gateway.registry.Lifecycle;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import jakarta.servlet.http.HttpServletResponse;

import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * REQ-S10-03 — RFC deprecation signaling on any response SERVED BY a DEPRECATED model:
 * <ul>
 *   <li>{@code Deprecation: @<unix-ts>} (RFC 9745) from the registry's {@code deprecated_at};</li>
 *   <li>{@code Sunset: <IMF-fixdate>} (RFC 8594) from {@code retirement_date};</li>
 *   <li>{@code Link: </v1/models/{successor}>; rel="successor-version"} when the successor edge
 *       exists.</li>
 * </ul>
 * Values come from the request's pinned snapshot; absent fields are OMITTED, never guessed.
 * The gateway is the documented right place to inject these centrally — no LLM gateway ships
 * them yet (design §6).
 */
public final class DeprecationHeaders {

    /** RFC 9110 IMF-fixdate (the HTTP date format Sunset requires). */
    private static final DateTimeFormatter HTTP_DATE =
            DateTimeFormatter.RFC_1123_DATE_TIME.withZone(ZoneOffset.UTC);

    private DeprecationHeaders() { }

    public static void apply(HttpServletResponse response, RegistrySnapshot snapshot, String servedModel) {
        if (snapshot == null || servedModel == null) {
            return;
        }
        RegistrySnapshot.ModelEntry entry = snapshot.models().get(servedModel);
        if (entry == null || entry.lifecycle() != Lifecycle.DEPRECATED) {
            return;   // ACTIVE/LEGACY serve carries none of these (T-9)
        }
        if (entry.deprecatedAt() != null) {
            response.setHeader("Deprecation", "@" + entry.deprecatedAt().getEpochSecond());
        }
        if (entry.retirementDate() != null) {
            response.setHeader("Sunset", HTTP_DATE.format(entry.retirementDate()));
        }
        if (entry.successorModel() != null && !entry.successorModel().isBlank()) {
            response.setHeader("Link",
                    "</v1/models/" + entry.successorModel() + ">; rel=\"successor-version\"");
        }
    }
}
