package dev.pointsman.gateway.tenancy;

import dev.pointsman.gateway.core.store.CoreProjector;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * CORE-3b: converts {@link CoreDualWriteListener}'s "inert only in a sliced test context"
 * claim from a Javadoc comment into something a real boot enforces. The listener degrades
 * silently by design when the projector bean is unavailable (getIfAvailable returns null) -
 * acceptable in a test slice, catastrophic in a running gateway after the flip: rows would be
 * created unprojected, every comparison for them would report not-comparable, the fallback
 * would quietly serve them from the old check, and the board would stay green while coverage
 * rots - the benign-mask failure through a different door.
 *
 * <p>One bean, one check: any context that scans this package (every real gateway boot) must
 * be able to resolve the projector, or startup fails loudly. HONEST LIMIT: a context so
 * misconfigured that this package is not scanned at all removes this check along with the
 * gates themselves - that failure cannot hide behind a green board.
 */
@Component
public class CoreDualWriteBootCheck implements InitializingBean {

    private final ObjectProvider<CoreProjector> projectorProvider;

    public CoreDualWriteBootCheck(ObjectProvider<CoreProjector> projectorProvider) {
        this.projectorProvider = projectorProvider;
    }

    @Override
    public void afterPropertiesSet() {
        if (projectorProvider.getIfAvailable() == null) {
            throw new IllegalStateException(
                    "CoreProjector is unavailable in a full gateway boot: dual-write would be "
                    + "silently inert and rows would be created unprojected. Refusing to start.");
        }
    }
}
