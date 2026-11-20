package dev.pointsman.gateway.intake;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Review finding 8.13: the intake permit lost to a {@code getAsyncContext()} race. The filter used
 * to attach its release listener in its {@code finally}, after the chain returned; a stream that
 * completed on another thread before that line left a request whose {@code isAsyncStarted()} had
 * read true and whose {@code getAsyncContext()} then threw - or accepted a listener that would
 * never fire. The semaphore has no eviction backstop, so each such permit was gone for good.
 *
 * <p>The race cannot be scheduled deterministically across threads, so the request below models
 * its outcome exactly: the stale-true {@code isAsyncStarted()} read and the post-completion
 * {@code getAsyncContext()} that throws, which is how Tomcat's request behaves once the async
 * cycle has completed. The chain starts async and completes it before returning, the shape a
 * cache-hit replay or an immediate in-band error has. Against the finally-attached listener this
 * threw out of the filter and left the gauge at one; with the listener bound inside
 * {@code startAsync} the permit is back before the chain even returns.
 */
class IntakeBackpressurePermitRaceTest {

    /** Spring's mock request, behaving like Tomcat's AFTER the async cycle completed. */
    static final class CompletedUnderTheFilter extends MockHttpServletRequest {
        private volatile boolean startAsyncCalled;
        volatile boolean completed;

        CompletedUnderTheFilter() {
            super("POST", "/v1/chat/completions");
            setAsyncSupported(true);
        }

        @Override
        public AsyncContext startAsync(ServletRequest request, ServletResponse response) {
            startAsyncCalled = true;
            return super.startAsync(request, response);
        }

        /** The stale read: the request thread saw the stream start and reads that it is still running. */
        @Override
        public boolean isAsyncStarted() {
            return startAsyncCalled;
        }

        /** Tomcat's rule once the cycle has completed. */
        @Override
        public AsyncContext getAsyncContext() {
            if (completed) {
                throw new IllegalStateException(
                        "It is illegal to call getAsyncContext() if the request is not in asynchronous mode");
            }
            return super.getAsyncContext();
        }
    }

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final IntakeBackpressureFilter filter =
            new IntakeBackpressureFilter(1, meters, new ObjectMapper());

    private double inFlight() {
        return meters.get("gateway.intake.in_flight").gauge().value();
    }

    @Test
    @DisplayName("8.13: a stream that completes before the filter's finally still returns its permit, and the filter does not throw")
    void aStreamCompletingUnderTheFilterReturnsItsPermit() {
        CompletedUnderTheFilter request = new CompletedUnderTheFilter();
        MockFilterChain chain = new MockFilterChain(new jakarta.servlet.http.HttpServlet() {
            @Override
            protected void service(jakarta.servlet.http.HttpServletRequest req,
                                   jakarta.servlet.http.HttpServletResponse res) {
                AsyncContext ctx = req.startAsync();   // the SseEmitter path: async begins...
                request.completed = true;              // ...and the stream ends on another thread
                ctx.complete();                        // before the request thread reaches the finally
            }
        });

        assertThatCode(() -> filter.doFilter(request, new MockHttpServletResponse(), chain))
                .as("the finally must not read the async context of a completed request")
                .doesNotThrowAnyException();
        assertThat(inFlight())
                .as("the permit is back: the ceiling is not shrunk by a fast stream")
                .isZero();
    }

    @Test
    @DisplayName("a stream that outlives the request thread keeps its permit until it completes")
    void aLongerStreamHoldsThePermitUntilItsTerminalSignal() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/chat/completions");
        request.setAsyncSupported(true);
        AtomicReference<AsyncContext> started = new AtomicReference<>();
        MockFilterChain chain = new MockFilterChain(new jakarta.servlet.http.HttpServlet() {
            @Override
            protected void service(jakarta.servlet.http.HttpServletRequest req,
                                   jakarta.servlet.http.HttpServletResponse res) {
                started.set(req.startAsync());
            }
        });

        filter.doFilter(request, new MockHttpServletResponse(), chain);
        assertThat(inFlight()).as("the permit belongs to the stream, not the request thread").isEqualTo(1.0);
        started.get().complete();
        assertThat(inFlight()).as("the terminal signal returns it").isZero();
    }

    @Test
    @DisplayName("a synchronous request returns its permit when the chain returns")
    void aSynchronousRequestReturnsItsPermitWithTheChain() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/chat/completions");
        filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());
        assertThat(inFlight()).isZero();
    }
}
