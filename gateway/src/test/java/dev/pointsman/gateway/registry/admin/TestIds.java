package dev.pointsman.gateway.registry.admin;

import java.lang.reflect.Field;
import java.util.UUID;

/**
 * Test-only: assigns a fixed {@code id} to a JPA entity whose id is normally DB-generated, so
 * mock-repository unit tests can build a provider row and a model row that reference each other by
 * id without a real database. Reflection is confined here — the production entities stay free of
 * test-only setters. Package {@code registry.admin} so it can reach the private id fields.
 */
public final class TestIds {

    private TestIds() { }

    public static RegistryProvider provider(UUID id, String name, String adapterType) {
        RegistryProvider p = new RegistryProvider(name, adapterType);
        set(p, id);
        return p;
    }

    /** Arc G: a sibling provider-credential row needs its generated id set the same way a
     *  provider row does - the composer reads it as the member's stable identity. */
    public static void setId(Object entity, UUID id) {
        set(entity, id);
    }

    private static void set(Object entity, UUID id) {
        try {
            Field f = entity.getClass().getDeclaredField("id");
            f.setAccessible(true);
            f.set(entity, id);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("could not set test id", e);
        }
    }
}
