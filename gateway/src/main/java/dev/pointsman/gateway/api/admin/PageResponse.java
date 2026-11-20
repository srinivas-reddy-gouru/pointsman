package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.data.domain.Page;

import java.time.Instant;
import java.util.List;
import java.util.function.Function;

/**
 * The one paginated-list wire shape, shared by every hierarchy list (Slice 1a). Deliberately
 * identical to {@code ObserveController.RequestPageResponse} — one pagination dialect across the
 * whole admin API, so the frontend's paginated-table hook consumes every level the same way.
 * snake_case like the rest of {@code /admin/**}.
 *
 * <p>Slice 3c: the optional rollup-freshness fields ride the page they describe. {@code rollupAsOf} is
 * when the spend on this page was last computed ({@code null} = the job has never run); {@code
 * rollupStaleWindow} is the displayed window's start, set ONLY when it's behind the current wall-clock
 * window (a no-traffic window carried under a fresh {@code as_of}) — the UI discloses "window of &lt;date&gt;"
 * only then. Both {@link JsonInclude.Include#NON_NULL}, so every non-rollup list serializes exactly as before.
 */
public record PageResponse<T>(
        List<T> items,
        int page,
        int size,
        @JsonProperty("total_items") long totalItems,
        @JsonProperty("total_pages") int totalPages,
        @JsonInclude(JsonInclude.Include.NON_NULL) @JsonProperty("rollup_as_of") Instant rollupAsOf,
        @JsonInclude(JsonInclude.Include.NON_NULL) @JsonProperty("rollup_stale_window") Instant rollupStaleWindow) {

    /** Map a Spring {@link Page} of entities to a page of view DTOs, preserving the paging metadata. */
    public static <E, T> PageResponse<T> of(Page<E> page, Function<E, T> view) {
        return of(page, view, null, null);
    }

    /** As {@link #of(Page, Function)}, carrying the rollup freshness (Slice 3c — the drill lists). */
    public static <E, T> PageResponse<T> of(Page<E> page, Function<E, T> view,
                                            Instant rollupAsOf, Instant rollupStaleWindow) {
        return new PageResponse<>(
                page.getContent().stream().map(view).toList(),
                page.getNumber(), page.getSize(), page.getTotalElements(), page.getTotalPages(),
                rollupAsOf, rollupStaleWindow);
    }
}
