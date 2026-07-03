package io.illg.gateway.registry.admin;

import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * The registry's control-plane REST surface — ADMIN-scoped like the identity admin CRUD. A model
 * or a price change is one call here: validated, written with a same-tx version bump, audited, and
 * propagated to every instance after commit. The data plane never reads these endpoints or the
 * tables behind them (the plane-separation invariant, pinned by the architecture test).
 */
@RestController
@RequestMapping("/admin/registry/models")
@PreAuthorize("hasRole('ADMIN')")
public class RegistryAdminController {

    private final RegistryAdminService service;

    public RegistryAdminController(RegistryAdminService service) {
        this.service = service;
    }

    @GetMapping
    public List<RegistryModelResponse> list() {
        return service.list();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public RegistryModelResponse create(@RequestBody RegistryModelRequest request) {
        return service.create(request);
    }

    @PutMapping("/{id}")
    public RegistryModelResponse update(@PathVariable UUID id, @RequestBody RegistryModelRequest request) {
        return service.update(id, request);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable UUID id) {
        service.delete(id);
    }
}
