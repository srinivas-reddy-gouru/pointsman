package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import dev.pointsman.gateway.core.limit.CalendarAnchor;
import dev.pointsman.gateway.core.limit.LimitAction;
import dev.pointsman.gateway.core.limit.LimitAmount;
import dev.pointsman.gateway.core.limit.LimitAttribute;
import dev.pointsman.gateway.core.limit.LimitRule;
import dev.pointsman.gateway.core.limit.LimitWindow;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.tenancy.AdminException;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The rules' wire shapes - snake_case, the closed vocabulary spelled in its wire names
 * ({@link LimitAttribute#wireName()}), enums case-insensitive on the way in and lowercase on the
 * way out. Nothing here decides anything: parse errors surface as the service's 400s, and every
 * semantic refusal (construction, conflict, clamp) already lives behind the door.
 */
public final class LimitRuleWire {

    private LimitRuleWire() {
    }

    /** The create body: a rule minus its id and scope, which the service supplies. */
    public record CreateLimitRuleRequest(
            @JsonProperty("applies_when") Map<String, String> appliesWhen,
            @JsonProperty("count_by") List<String> countBy,
            @JsonProperty("amount") String amount,
            @JsonProperty("budget") BigDecimal budget,
            @JsonProperty("window") WindowWire window,
            @JsonProperty("action") String action,
            @JsonProperty("action_duration_seconds") Long actionDurationSeconds,
            @JsonProperty("degrade_to") String degradeTo) {

        public IdentityAdminService.LimitRuleDraft toDraft() {
            try {
                Map<LimitAttribute, String> when = new LinkedHashMap<>();
                if (appliesWhen != null) {
                    appliesWhen.forEach((k, v) -> when.put(LimitAttribute.fromWire(k), v));
                }
                // The one attribute with a closed VALUE set: a rule naming an endpoint the gateway
                // does not serve would be stored and never match - the defect that kept the
                // attribute off the surface, recreated one value at a time. Normalised to the
                // wire spelling so the engine's equality match sees one form.
                if (when.containsKey(LimitAttribute.ENDPOINT)) {
                    when.put(LimitAttribute.ENDPOINT,
                            dev.pointsman.gateway.core.limit.RequestEndpoint
                                    .fromWire(when.get(LimitAttribute.ENDPOINT)).wireName());
                }
                List<LimitAttribute> by = countBy == null ? List.of()
                        : countBy.stream().map(LimitAttribute::fromWire).toList();
                if (amount == null || window == null || action == null) {
                    throw new IllegalArgumentException(
                            "a rule needs amount, window and action (and a budget)");
                }
                return new IdentityAdminService.LimitRuleDraft(when, by,
                        LimitAmount.valueOf(amount.toUpperCase(java.util.Locale.ROOT)),
                        budget,
                        window.toWindow(),
                        LimitAction.valueOf(action.toUpperCase(java.util.Locale.ROOT)),
                        actionDurationSeconds == null ? null : Duration.ofSeconds(actionDurationSeconds),
                        degradeTo);
            } catch (IllegalArgumentException e) {
                throw AdminException.badRequest(e.getMessage());
            }
        }
    }

    public record WindowWire(
            @JsonProperty("kind") String kind,
            @JsonProperty("count") Integer count,
            @JsonProperty("unit") String unit,
            @JsonProperty("anchor_zone") String anchorZone,
            @JsonProperty("anchor_reset_time") String anchorResetTime,
            @JsonProperty("anchor_day") Integer anchorDay) {

        LimitWindow toWindow() {
            if (kind == null || unit == null) {
                throw new IllegalArgumentException("a window needs kind and unit");
            }
            CalendarAnchor anchor = anchorZone == null && anchorResetTime == null && anchorDay == null
                    ? null
                    : new CalendarAnchor(
                            ZoneId.of(anchorZone == null ? "UTC" : anchorZone),
                            anchorResetTime == null ? LocalTime.MIDNIGHT : LocalTime.parse(anchorResetTime),
                            anchorDay);
            return new LimitWindow(
                    LimitWindow.Kind.valueOf(kind.toUpperCase(java.util.Locale.ROOT)),
                    count == null ? 1 : count,
                    LimitWindow.Unit.valueOf(unit.toUpperCase(java.util.Locale.ROOT)),
                    anchor);
        }

        static WindowWire from(LimitWindow w) {
            CalendarAnchor a = w.anchor();
            return new WindowWire(
                    w.kind().name().toLowerCase(java.util.Locale.ROOT),
                    w.count(),
                    w.unit().name().toLowerCase(java.util.Locale.ROOT),
                    a == null ? null : a.zone().getId(),
                    a == null ? null : a.resetTime().toString(),
                    a == null ? null : a.dayOfPeriod());
        }
    }

    /** One listed (or just-created) rule. {@code inherited} rules carry the level they come
     *  from; a local rule that composes with an inherited one carries {@code composes_with} -
     *  the BINDING ancestor rule's id, identified by the server so the client never
     *  reimplements identity. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record LimitRuleResponse(
            @JsonProperty("id") UUID id,
            @JsonProperty("applies_when") Map<String, String> appliesWhen,
            @JsonProperty("count_by") List<String> countBy,
            @JsonProperty("amount") String amount,
            @JsonProperty("budget") BigDecimal budget,
            @JsonProperty("window") WindowWire window,
            @JsonProperty("action") String action,
            @JsonProperty("action_duration_seconds") Long actionDurationSeconds,
            @JsonProperty("degrade_to") String degradeTo,
            @JsonProperty("inherited") boolean inherited,
            @JsonProperty("from") String from,
            @JsonProperty("composes_with") UUID composesWith) {

        public static LimitRuleResponse from(IdentityAdminService.ScopedRule scoped) {
            LimitRule r = scoped.rule();
            Map<String, String> when = new LinkedHashMap<>();
            r.appliesWhen().forEach((k, v) -> when.put(k.wireName(), v));
            return new LimitRuleResponse(
                    r.id(), when,
                    r.countBy().stream().map(LimitAttribute::wireName).toList(),
                    r.amount().name().toLowerCase(java.util.Locale.ROOT),
                    r.budget(),
                    WindowWire.from(r.window()),
                    r.action().name().toLowerCase(java.util.Locale.ROOT),
                    r.actionDuration() == null ? null : r.actionDuration().toSeconds(),
                    r.degradeTo(),
                    scoped.inheritedFrom() != null,
                    scoped.inheritedFrom(),
                    scoped.composesWith());
        }
    }
}
