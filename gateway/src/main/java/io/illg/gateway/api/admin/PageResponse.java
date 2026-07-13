package io.illg.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.data.domain.Page;

import java.util.List;
import java.util.function.Function;

/**
 * The one paginated-list wire shape, shared by every hierarchy list (Slice 1a). Deliberately
 * identical to {@code ObserveController.RequestPageResponse} — one pagination dialect across the
 * whole admin API, so the frontend's paginated-table hook consumes every level the same way.
 * snake_case like the rest of {@code /admin/**}.
 */
public record PageResponse<T>(
        List<T> items,
        int page,
        int size,
        @JsonProperty("total_items") long totalItems,
        @JsonProperty("total_pages") int totalPages) {

    /** Map a Spring {@link Page} of entities to a page of view DTOs, preserving the paging metadata. */
    public static <E, T> PageResponse<T> of(Page<E> page, Function<E, T> view) {
        return new PageResponse<>(
                page.getContent().stream().map(view).toList(),
                page.getNumber(), page.getSize(), page.getTotalElements(), page.getTotalPages());
    }
}
