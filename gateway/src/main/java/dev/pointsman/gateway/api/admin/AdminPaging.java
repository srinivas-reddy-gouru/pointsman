package dev.pointsman.gateway.api.admin;

import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

import java.util.Map;

/**
 * Slice 1a — the paginated-list request contract, enforced in ONE place so every hierarchy list
 * shares it (page/size bounds + a whitelisted sort). Two invariants live here:
 *
 * <ul>
 *   <li><b>M-PAGE-BOUNDED</b>: {@code size} is clamped to {@code [1, MAX_PAGE_SIZE]} and {@code page}
 *       to {@code >= 0} — no caller can ask for an unbounded scan (the {@code ObserveController}
 *       precedent, one number for the whole admin API).</li>
 *   <li><b>Sort safety</b>: only columns the 100k-row probe proves index-backable are accepted; an
 *       unknown/expensive sort field falls back to the default (never a filesort on a huge parent).
 *       Wire form: {@code sort=name} (asc) or {@code sort=-created_at} (desc).</li>
 * </ul>
 */
public final class AdminPaging {

    public static final int MAX_PAGE_SIZE = 100;   // the ObserveController precedent
    public static final int DEFAULT_PAGE_SIZE = 25;

    private AdminPaging() { }

    /**
     * @param whitelist wire sort key → entity property (the ONLY sortable columns for this level)
     * @param defaultSort applied when {@code sort} is absent or not whitelisted
     */
    public static Pageable of(int page, int size, String sort,
                              Map<String, String> whitelist, Sort defaultSort) {
        int boundedPage = Math.max(0, page);
        int boundedSize = Math.min(Math.max(1, size), MAX_PAGE_SIZE);
        return PageRequest.of(boundedPage, boundedSize, resolveSort(sort, whitelist, defaultSort));
    }

    /** Strict bounds for additive inventory APIs; legacy hierarchy clamping stays compatible. */
    public static Pageable browse(int page, int size, String search, Sort sort) {
        if (page < 0 || page > 100000 || size < 1 || size > MAX_PAGE_SIZE || search.length() > 200) {
            throw dev.pointsman.gateway.tenancy.AdminException.badRequest(
                    "page must be 0..100000, size 1..100 and search at most 200 characters");
        }
        return PageRequest.of(page, size, sort);
    }

    private static Sort resolveSort(String sort, Map<String, String> whitelist, Sort defaultSort) {
        if (sort == null || sort.isBlank()) {
            return defaultSort;
        }
        String raw = sort.trim();
        boolean desc = raw.startsWith("-");
        String key = desc ? raw.substring(1) : raw;
        String property = whitelist.get(key);
        if (property == null) {
            return defaultSort;   // never trust an arbitrary field into ORDER BY
        }
        return Sort.by(desc ? Sort.Direction.DESC : Sort.Direction.ASC, property);
    }
}
