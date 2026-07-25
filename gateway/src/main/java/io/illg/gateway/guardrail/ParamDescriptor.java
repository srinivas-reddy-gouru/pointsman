package io.illg.gateway.guardrail;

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
 * trap) - representable, never collapsed into {@code none}. {@code intersection} is
 * allowed-models' RULED set clamp (P5c) - a vocabulary extension over the build prompt, which
 * omitted it; calling it {@code none} would be false. Do not infer direction from a name.
 *
 * <p><b>secret</b>: the value is NEVER serialized anywhere - the projection serves presence only
 * (the six-surface credential sentinel gaining its seventh surface). Writes are allowed (that is
 * how a credential gets set); reads never echo.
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
        Boolean present) {   // secret params only: is a non-blank value in effect right now

    public enum Shape { BOUNDED_INT, STRING_SET, ENUM, BOOL, STRING, URL }

    public enum Clazz { LIVE, BOOT }

    public enum Clamp { MIN, MAX, NONE, UNRULED, INTERSECTION }

    // - compact factories: the rule files read better when a declaration is one line -

    public static ParamDescriptor boundedInt(String name, int min, int max) {
        return new ParamDescriptor(name, Shape.BOUNDED_INT, null, min, max, Clazz.LIVE, Clamp.NONE, false, null);
    }

    public static ParamDescriptor boundedInt(String name, int min, int max, Clamp clamp) {
        return new ParamDescriptor(name, Shape.BOUNDED_INT, null, min, max, Clazz.LIVE, clamp, false, null);
    }

    public static ParamDescriptor stringSet(String name) {
        return new ParamDescriptor(name, Shape.STRING_SET, null, null, null, Clazz.LIVE, Clamp.NONE, false, null);
    }

    public static ParamDescriptor stringSet(String name, List<String> members, Clamp clamp) {
        return new ParamDescriptor(name, Shape.STRING_SET, members, null, null, Clazz.LIVE, clamp, false, null);
    }

    public static ParamDescriptor enumOf(String name, List<String> members) {
        return new ParamDescriptor(name, Shape.ENUM, members, null, null, Clazz.LIVE, Clamp.NONE, false, null);
    }

    public static ParamDescriptor enumOf(String name, List<String> members, Clamp clamp) {
        return new ParamDescriptor(name, Shape.ENUM, members, null, null, Clazz.LIVE, clamp, false, null);
    }

    public static ParamDescriptor bool(String name) {
        return new ParamDescriptor(name, Shape.BOOL, null, null, null, Clazz.LIVE, Clamp.NONE, false, null);
    }

    public static ParamDescriptor string(String name) {
        return new ParamDescriptor(name, Shape.STRING, null, null, null, Clazz.LIVE, Clamp.NONE, false, null);
    }

    public static ParamDescriptor url(String name) {
        return new ParamDescriptor(name, Shape.URL, null, null, null, Clazz.LIVE, Clamp.NONE, false, null);
    }

    /** The rule computes {@code present} at declaration time - only the rule knows its boot
     *  default, and presence (never the value) is what the wire serves. */
    public static ParamDescriptor secret(String name, boolean present) {
        return new ParamDescriptor(name, Shape.STRING, null, null, null, Clazz.LIVE, Clamp.NONE, true, present);
    }

    public static ParamDescriptor boot(String name, Shape shape) {
        return new ParamDescriptor(name, shape, null, null, null, Clazz.BOOT, Clamp.NONE, false, null);
    }
}
