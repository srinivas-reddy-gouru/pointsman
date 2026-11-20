package dev.pointsman.gateway.control;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** The single-row control-plane version counter (V47), the registry_version shape applied again. */
@Entity
@Table(name = "control_version")
public class ControlVersion {

    @Id
    @Column(nullable = false, updatable = false)
    private Integer id = 1;

    @Column(name = "version", nullable = false)
    private long version;

    protected ControlVersion() { }   // JPA

    public Integer getId()   { return id; }
    public long getVersion() { return version; }
}
