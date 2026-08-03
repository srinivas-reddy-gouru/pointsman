package io.illg.gateway.core.store;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.illg.gateway.core.limit.CalendarAnchor;
import io.illg.gateway.core.limit.LimitAction;
import io.illg.gateway.core.limit.LimitAmount;
import io.illg.gateway.core.limit.LimitAttribute;
import io.illg.gateway.core.limit.LimitRule;
import io.illg.gateway.core.limit.LimitWindow;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * One limit-rule row (V30). The domain record lives in {@code core.limit}, framework-free; this
 * entity is its storage shape and the ONLY place the two meet ({@link #fromDomain}/{@link #toDomain}).
 *
 * <h2>applies_when / count_by are TEXT holding JSON - a decision, not a shrug</h2>
 * The fast suite runs H2 from these annotations while Postgres runs the migration, so an
 * engine-specific column type ({@code jsonb}) would make the two diverge exactly where the
 * estate cannot see it. Plain TEXT is byte-identical on both engines, and nothing queries INTO
 * the structures - the data plane will load whole rules into a snapshot (the settings-table
 * pattern), so structured indexing buys nothing. {@code applies_when} serializes with SORTED
 * keys so one rule has one stored spelling; {@code count_by} keeps its declared order (the
 * partition dimensions' order is part of what was configured).
 *
 * <h2>budget is NUMERIC(20,6) - one column for two kinds of number</h2>
 * Six decimal places carry money at the micro precision the budget engine already uses; fourteen
 * integer digits carry any realistic request or token count. Both fit without loss, and the
 * domain record fixes scale 6 at construction so a rule always equals its own reload.
 */
@Entity
@Table(name = "limit_rules")
public class LimitRuleEntity {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "scope_id", nullable = false)
    private UUID scopeId;

    @Column(name = "applies_when", nullable = false)
    private String appliesWhen;

    @Column(name = "count_by", nullable = false)
    private String countBy;

    @Column(name = "amount", nullable = false)
    private String amount;

    @Column(name = "budget", nullable = false, precision = 20, scale = 6)
    private BigDecimal budget;

    @Column(name = "window_kind", nullable = false)
    private String windowKind;

    @Column(name = "window_count", nullable = false)
    private int windowCount;

    @Column(name = "window_unit", nullable = false)
    private String windowUnit;

    @Column(name = "anchor_zone")
    private String anchorZone;

    @Column(name = "anchor_reset_time")
    private String anchorResetTime;

    @Column(name = "anchor_day")
    private Integer anchorDay;

    @Column(name = "action", nullable = false)
    private String action;

    @Column(name = "action_applies_to", nullable = false)
    private String actionAppliesTo;

    @Column(name = "action_duration_seconds")
    private Long actionDurationSeconds;

    @Column(name = "degrade_to")
    private String degradeTo;

    protected LimitRuleEntity() {
    }

    /** Domain → storage. Total: every component of the record lands in a column. Refuses an
     *  action the engine does not honour yet - the write path is HERE, the only place the domain
     *  meets storage, and a stored value nothing honours is the lying-controls defect. */
    public static LimitRuleEntity fromDomain(LimitRule rule) {
        if (!rule.action().isImplemented()) {
            throw new IllegalArgumentException("limit action " + rule.action().name()
                    + " is not yet implemented - refusing to store a value the engine would not "
                    + "honour (it will not be silently treated as BLOCK)");
        }
        LimitRuleEntity e = new LimitRuleEntity();
        e.id = rule.id();
        e.scopeId = rule.scopeId();
        e.appliesWhen = writeAppliesWhen(rule.appliesWhen());
        e.countBy = writeCountBy(rule.countBy());
        e.amount = rule.amount().name();
        e.budget = rule.budget();
        e.windowKind = rule.window().kind().name();
        e.windowCount = rule.window().count();
        e.windowUnit = rule.window().unit().name();
        CalendarAnchor anchor = rule.window().anchor();
        e.anchorZone = anchor == null ? null : anchor.zone().getId();
        e.anchorResetTime = anchor == null ? null : anchor.resetTime().toString();
        e.anchorDay = anchor == null ? null : anchor.dayOfPeriod();
        e.action = rule.action().name();
        e.actionAppliesTo = rule.actionAppliesTo().name();
        e.actionDurationSeconds = rule.actionDuration() == null ? null : rule.actionDuration().toSeconds();
        e.degradeTo = rule.degradeTo();
        return e;
    }

    /** Storage → domain. Runs THROUGH the record's constructor, so a malformed row (hand-edited
     *  attribute, lost anchor half) is rejected at load rather than acted on. */
    public LimitRule toDomain() {
        CalendarAnchor anchor = anchorZone == null && anchorResetTime == null && anchorDay == null
                ? null
                : new CalendarAnchor(ZoneId.of(anchorZone), LocalTime.parse(anchorResetTime), anchorDay);
        return new LimitRule(
                id,
                scopeId,
                readAppliesWhen(appliesWhen),
                readCountBy(countBy),
                LimitAmount.valueOf(amount),
                budget,
                new LimitWindow(LimitWindow.Kind.valueOf(windowKind), windowCount,
                        LimitWindow.Unit.valueOf(windowUnit), anchor),
                LimitAction.valueOf(action),
                LimitAttribute.valueOf(actionAppliesTo),
                actionDurationSeconds == null ? null : Duration.ofSeconds(actionDurationSeconds),
                degradeTo);
    }

    private static String writeAppliesWhen(Map<LimitAttribute, String> appliesWhen) {
        Map<String, String> sorted = new TreeMap<>();
        appliesWhen.forEach((k, v) -> sorted.put(k.wireName(), v));
        return writeJson(sorted);
    }

    private static Map<LimitAttribute, String> readAppliesWhen(String json) {
        Map<LimitAttribute, String> out = new LinkedHashMap<>();
        readJson(json, Map.class).forEach((k, v) ->
                out.put(LimitAttribute.fromWire(String.valueOf(k)), String.valueOf(v)));
        return out;
    }

    private static String writeCountBy(List<LimitAttribute> countBy) {
        return writeJson(countBy.stream().map(LimitAttribute::wireName).toList());
    }

    private static List<LimitAttribute> readCountBy(String json) {
        List<LimitAttribute> out = new ArrayList<>();
        for (Object wire : readJson(json, List.class)) {
            out.add(LimitAttribute.fromWire(String.valueOf(wire)));
        }
        return out;
    }

    private static String writeJson(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("unserializable limit-rule structure", e);
        }
    }

    private static <T> T readJson(String json, Class<T> type) {
        try {
            return JSON.readValue(json, type);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("malformed stored limit-rule structure: " + json, e);
        }
    }
}
