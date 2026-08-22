package dev.pointsman.gateway.guardrail;

import java.util.List;

/**
 * UX-4 - one param's shape and honesty class, DECLARED BESIDE THE READ PATH (each rule overrides
 * {@link Guardrail#paramDescriptors()} in the same file that reads the params), so the declaration
 * and the read cannot drift in separate places. This is the anti-frozen-map rule applied to shape:
 * a central switch keyed by rule name would be the GUARDS map again; the FE inventing shapes would
 * be worse. A rule that declares nothing renders read-only (the safe default), never a guessed
 * control.
 *
 * <p>The descriptor is ONE SOURCE for two consumers: the control-effective projection (the editor
 * draws its controls from it) and the settings write path (validateFacets enforces it - shapes,
 * members, ranges, and the class rules below). What the editor renders and what the server
 * accepts can therefore never disagree.
 *
 * <p><b>class</b>: {@code live} (the rule reads it per-request through settings/resolver) or
 * {@code boot} (captured at construction, never re-read). A boot param's WRITE IS REFUSED by the
 * validator - the store accepting a value nothing reads would be a lying control with a
 * persistence layer behind it (the generalized {@code patterns} precedent).
 *
 * <p><b>clamp</b>: {@code min | max | none | unruled | intersection}. {@code unruled} is the
 * recorded plan-doc state (vendor category/threshold params, the GR-5 detection-set direction
 * trap) - representable, never collapsed into {@code none}. {@code intersection} is the RULED
 * set clamp (P5c; narrower = stricter, empty = universe) - currently with no declaring rule
 * (allowed-models, its first declarer, retired into the identity allow-set), kept because the
 * resolver machinery and its pins remain and a future set-clamped rule declares it rather than
 * reinventing it. Do not infer direction from a name.
 *
 * <p><b>unsetValue</b>: what ABSENCE looks like for this param, declared separately from how
 * values COMBINE. Most numeric caps have no sentinel - every value is a value, and 0 is the
 * strictest. The count rules are the exception: {@code max <= 0} means NO CEILING there, and 0
 * is their shipped default, so a MIN clamp over an unset global silently produced "unlimited"
 * and the rule could never fire. The clamp therefore SKIPS unset values and mins what remains.
 * Declared rather than inferred, and kept out of {@link Clamp} deliberately: how values combine
 * and what absence looks like are different facts, and a MIN_WHERE_SET operator would invite a
 * MAX_WHERE_SET next until the operator list is a pile of exceptions - which is the disease
 * these descriptors exist to cure.
 *
 * <p><b>secret</b>: the value is NEVER serialized anywhere - the projection serves presence only
 * (the six-surface credential sentinel gaining its seventh surface). Writes are allowed (that is
 * how a credential gets set); reads never echo.
 *
 * <p><b>defaultValue</b>: the param's boot fallback, for the projection to serve when no stored
 * value exists. <b>It must REFERENCE the value the read path uses - the same field or constant -
 * never restate it</b>: a copied literal looks identical and drifts the first time someone changes
 * one side, which is the two-screens defect these descriptors exist to end. Declared via
 * {@link #withDefault} in {@code paramDescriptors()}, which runs on the constructed rule, so the
 * boot field the read path falls back to is directly in reach. The default's RUNTIME TYPE also
 * tells the projection which settings accessor the read path uses (Integer → intParam, Boolean →
 * boolParam, String → stringParam, Collection → stringSetParam) - and because the default
 * references the read path's own fallback, that type matches by construction. A param with no
 * declared default is served NO value by the projection - the safe posture, never a guess.
 */
public record ParamDescriptor(
        String name,
        Shape shape,
        List<String> members,   // enum members; also the closed vocabulary for a members-bounded set
        Integer min,            // bounded_int only
        Integer max,            // bounded_int only
        Clazz clazz,
        Clamp clamp,
        boolean secret,
        Boolean present,   // secret params only: is a non-blank value in effect right now
        Integer unsetValue,     // bounded_int only: the value that MEANS "no ceiling set" (see below)
        Object defaultValue) {  // the read path's boot fallback, BY REFERENCE (see above)

    public enum Shape { BOUNDED_INT, STRING_SET, ENUM, BOOL, STRING, URL }

    public enum Clazz { LIVE, BOOT }

    // INTERSECTION was removed by the Arc D composition census (its only declarer retired
    // with V29, and its law - empty means universe, relax may widen - conflicted with the
    // identity allow-list's; an unused operator with a conflicting law is how a second
    // composition gets resurrected silently). A future set-shaped param picks its operator
    // deliberately, against the census, rather than inheriting this one.
    public enum Clamp { MIN, MAX, NONE, UNRULED }

    // - compact factories: the rule files read better when a declaration is one line -

    public static ParamDescriptor boundedInt(String name, int min, int max) {
        return new ParamDescriptor(name, Shape.BOUNDED_INT, null, min, max, Clazz.LIVE, Clamp.NONE,
                false, null, null, null);
    }

    public static ParamDescriptor boundedInt(String name, int min, int max, Clamp clamp) {
        return new ParamDescriptor(name, Shape.BOUNDED_INT, null, min, max, Clazz.LIVE, clamp,
                false, null, null, null);
    }

    /** A bounded int whose {@code unsetValue} MEANS "not set" - the clamp skips it (see above). */
    public static ParamDescriptor boundedInt(String name, int min, int max, Clamp clamp, int unsetValue) {
        return new ParamDescriptor(name, Shape.BOUNDED_INT, null, min, max, Clazz.LIVE, clamp,
                false, null, unsetValue, null);
    }

    /** True when {@code value} is this param's declared "not set" marker. */
    public boolean isUnset(int value) {
        return unsetValue != null && unsetValue == value;
    }

    /**
     * THE one place a param's unset marker is read, so the resolver (request path) and the
     * control-effective projection (admin surface) cannot disagree about what absence means.
     * Null when the param declares no sentinel - every value is then a real value.
     */
    public static Integer unsetOf(List<ParamDescriptor> descriptors, String key) {
        if (descriptors == null) {
            return null;
        }
        return descriptors.stream()
                .filter(d -> d.name().equals(key))
                .map(ParamDescriptor::unsetValue)
                .findFirst().orElse(null);
    }

    public static ParamDescriptor stringSet(String name) {
        return new ParamDescriptor(name, Shape.STRING_SET, null, null, null, Clazz.LIVE, Clamp.NONE, false, null, null, null);
    }

    public static ParamDescriptor stringSet(String name, List<String> members, Clamp clamp) {
        return new ParamDescriptor(name, Shape.STRING_SET, members, null, null, Clazz.LIVE, clamp, false, null, null, null);
    }

    public static ParamDescriptor enumOf(String name, List<String> members) {
        return new ParamDescriptor(name, Shape.ENUM, members, null, null, Clazz.LIVE, Clamp.NONE, false, null, null, null);
    }

    public static ParamDescriptor enumOf(String name, List<String> members, Clamp clamp) {
        return new ParamDescriptor(name, Shape.ENUM, members, null, null, Clazz.LIVE, clamp, false, null, null, null);
    }

    public static ParamDescriptor bool(String name) {
        return new ParamDescriptor(name, Shape.BOOL, null, null, null, Clazz.LIVE, Clamp.NONE, false, null, null, null);
    }

    public static ParamDescriptor string(String name) {
        return new ParamDescriptor(name, Shape.STRING, null, null, null, Clazz.LIVE, Clamp.NONE, false, null, null, null);
    }

    public static ParamDescriptor url(String name) {
        return new ParamDescriptor(name, Shape.URL, null, null, null, Clazz.LIVE, Clamp.NONE, false, null, null, null);
    }

    /** The rule computes {@code present} at declaration time - only the rule knows its boot
     *  default, and presence (never the value) is what the wire serves. */
    public static ParamDescriptor secret(String name, boolean present) {
        return new ParamDescriptor(name, Shape.STRING, null, null, null, Clazz.LIVE, Clamp.NONE, true, present, null, null);
    }

    public static ParamDescriptor boot(String name, Shape shape) {
        return new ParamDescriptor(name, shape, null, null, null, Clazz.BOOT, Clamp.NONE, false, null, null, null);
    }

    /** This descriptor with the read path's boot fallback attached - pass the SAME field or
     *  constant the read falls back to, never a copied literal (see the class doc). */
    public ParamDescriptor withDefault(Object defaultValue) {
        return new ParamDescriptor(name, shape, members, min, max, clazz, clamp, secret, present,
                unsetValue, defaultValue);
    }
}
