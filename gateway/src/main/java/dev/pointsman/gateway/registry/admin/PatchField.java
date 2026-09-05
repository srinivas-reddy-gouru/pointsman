package dev.pointsman.gateway.registry.admin;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.BeanProperty;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.deser.ContextualDeserializer;

import java.io.IOException;
import java.util.Objects;

/**
 * One field of a PATCH body, with the wire's two silences kept apart (review finding 8.12).
 *
 * <p>A JSON body can say three things about a field: nothing (the property is absent), "null"
 * (the property is present and null), or a value. A plain {@code Long} collapses the first two
 * into one {@code null}, and so does {@code Optional} under Jackson's jdk8 module, which returns
 * an empty Optional for an absent creator property as well as for an explicit null. This type
 * keeps them apart at the one place it can be done: the deserializer returns {@code null} for an
 * ABSENT property ({@link Deserializer#getAbsentValue}) and a {@link #clear() clear} marker for an
 * EXPLICIT null ({@link Deserializer#getNullValue}). A record component of this type therefore
 * reads: {@code null} = keep the row's value, {@code clears()} = clear it, otherwise set it.
 *
 * @param <T> the field's value type
 */
@JsonDeserialize(using = PatchField.Deserializer.class)
public final class PatchField<T> {

    private static final PatchField<?> CLEAR = new PatchField<>(null, true);

    private final T value;
    private final boolean clear;

    private PatchField(T value, boolean clear) {
        this.value = value;
        this.clear = clear;
    }

    /** The field is present with a value: set it. */
    public static <T> PatchField<T> of(T value) {
        return new PatchField<>(Objects.requireNonNull(value, "use clear() for an explicit null"), false);
    }

    /** The field is present and null: clear it. */
    @SuppressWarnings("unchecked")
    public static <T> PatchField<T> clear() {
        return (PatchField<T>) CLEAR;
    }

    public boolean clears() {
        return clear;
    }

    /** The value to set; null when this is a clear. */
    public T value() {
        return value;
    }

    @Override
    public String toString() {
        return clear ? "PatchField[clear]" : "PatchField[" + value + "]";
    }

    /** Absent -> null, explicit null -> clear, a value -> of(value); the value type comes from the property. */
    public static final class Deserializer extends JsonDeserializer<PatchField<?>>
            implements ContextualDeserializer {

        private final JavaType valueType;

        public Deserializer() {
            this(null);
        }

        private Deserializer(JavaType valueType) {
            this.valueType = valueType;
        }

        @Override
        public JsonDeserializer<?> createContextual(DeserializationContext ctxt, BeanProperty property) {
            JavaType type = property != null ? property.getType() : ctxt.getContextualType();
            JavaType contained = type == null ? null : type.containedType(0);
            return new Deserializer(contained != null ? contained : ctxt.constructType(Object.class));
        }

        @Override
        public PatchField<?> deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            Object value = ctxt.readValue(p, valueType != null ? valueType : ctxt.constructType(Object.class));
            return value == null ? CLEAR : new PatchField<>(value, false);
        }

        /** The property was present and null: the operator is clearing the field. */
        @Override
        public PatchField<?> getNullValue(DeserializationContext ctxt) {
            return CLEAR;
        }

        /** The property was absent: the body says nothing about this field. */
        @Override
        public Object getAbsentValue(DeserializationContext ctxt) {
            return null;
        }
    }
}
