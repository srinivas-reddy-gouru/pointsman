package dev.pointsman.gateway.registry.admin;

import dev.pointsman.gateway.tenancy.AdminException;
import org.springframework.data.domain.PageRequest;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Bounded control-plane browsing. Offset pages are a live view, not an export snapshot. */
public record RegistryPage<T>(List<T> items, long total, int page, int size, Map<String, Long> modelCounts) {
    static PageRequest request(int page, int size, String search) {
        if (page < 0 || page > 100000 || size < 1 || size > 100 || search.length() > 200) {
            throw AdminException.badRequest("page must be 0..100000, size 1..100 and search at most 200 characters");
        }
        return PageRequest.of(page, size);
    }
    static String query(String search) { return search.strip().toLowerCase(Locale.ROOT); }
}
