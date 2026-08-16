package dev.pointsman.gateway.registry.admin;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * The single-row {@code registry_version} counter (V6, {@code id} fixed at 1). Bumped in the SAME
 * transaction as any {@code models} mutation, so every snapshot can name the exact registry state it
 * was built from and the {@code gateway.registry.version} gauge makes instance convergence visible.
 */
@Entity
@Table(name = "registry_version")
public class RegistryVersion {

    @Id
    @Column(nullable = false, updatable = false)
    private Integer id = 1;

    @Column(name = "version", nullable = false)
    private long version;

    protected RegistryVersion() { }   // JPA

    public Integer getId()   { return id; }
    public long getVersion() { return version; }
}
