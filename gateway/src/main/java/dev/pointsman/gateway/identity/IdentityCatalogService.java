package dev.pointsman.gateway.identity;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Read-only construction of the same identity the key resolver uses, without credentials or cache writes. */
@Service
public class IdentityCatalogService {
    private final IdentityResolver resolver;
    public IdentityCatalogService(IdentityResolver resolver) { this.resolver=resolver; }
    @Transactional(readOnly=true)
    public IdentityBundle of(ApiKey key) { return resolver.buildBundle(key); }
}
