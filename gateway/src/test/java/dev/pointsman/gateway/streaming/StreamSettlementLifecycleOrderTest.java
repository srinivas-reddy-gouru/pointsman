package dev.pointsman.gateway.streaming;

import org.junit.jupiter.api.Test;
import org.springframework.boot.web.context.WebServerGracefulShutdownLifecycle;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.Shutdown;
import org.springframework.boot.web.servlet.context.AnnotationConfigServletWebServerApplicationContext;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * THE STOP ORDER, AGAINST BOOT'S REAL WEB-SERVER LIFECYCLES. A unit test that asserted the phase constant proved
 * nothing about order: the constant said "last" and Spring stopped it first. This starts an embedded Tomcat with
 * graceful shutdown, registers the executor beside Boot's own {@code webServerGracefulShutdown} and
 * {@code webServerStartStop} beans, closes the context, and reads what actually happened: the executor stops after
 * the connector is closed, and a settlement submitted while the drain is still running is accepted, not rejected.
 */
class StreamSettlementLifecycleOrderTest {

    static final List<String> STOPPED = new CopyOnWriteArrayList<>();

    @Configuration
    static class Beans {
        @Bean
        TomcatServletWebServerFactory tomcat() {
            TomcatServletWebServerFactory factory = new TomcatServletWebServerFactory(0);
            factory.setShutdown(Shutdown.GRACEFUL);
            return factory;
        }

        @Bean
        StreamSettlementExecutor streamSettlementExecutor() {
            return new StreamSettlementExecutor(5_000) {
                @Override
                public void stop() {
                    STOPPED.add("executor");
                    super.stop();
                }
            };
        }

        /** A request accepted before the shutdown began and still open: the controller's ticket. */
        @Bean
        StreamSettlementExecutor.Ticket openRequest(StreamSettlementExecutor executor) {
            StreamSettlementExecutor.Ticket ticket = executor.accept();
            ticket.handOffToStream();
            return ticket;
        }

        /** Stops one phase after the drain and BEFORE the server stop: exactly when a request that finished during
         *  the drain submits its settlement. It must find the executor open. The open ticket is settled from a
         *  separate thread a moment AFTER the server stop, the way a stream the stop cut settles; the executor must
         *  still be waiting for it. */
        @Bean
        SmartLifecycle drainedRequestSettles(StreamSettlementExecutor executor, StreamSettlementExecutor.Ticket openRequest) {
            return new SmartLifecycle() {
                final AtomicBoolean running = new AtomicBoolean();

                @Override public void start() { running.set(true); }

                @Override public void stop() {
                    running.set(false);
                    STOPPED.add("drained-request");
                    AtomicBoolean ran = new AtomicBoolean();
                    executor.settle(() -> ran.set(true));
                    STOPPED.add(ran.get() ? "settled-during-drain" : "settlement-lost");
                    Thread.ofVirtual().start(() -> {
                        try {
                            Thread.sleep(400);   // lands after the server stop and after the executor's own stop began
                        } catch (InterruptedException ignored) {
                            return;
                        }
                        executor.settle(openRequest, () -> STOPPED.add("cut-stream-settled"));
                    });
                }

                @Override public boolean isRunning() { return running.get(); }

                @Override public int getPhase() { return WebServerGracefulShutdownLifecycle.SMART_LIFECYCLE_PHASE - 1; }
            };
        }
    }

    @Test
    void theExecutorStopsAfterTheWebServerAndAcceptsSettlementsThroughTheDrain() {
        STOPPED.clear();
        AnnotationConfigServletWebServerApplicationContext context =
                new AnnotationConfigServletWebServerApplicationContext();
        context.register(Beans.class);
        context.refresh();
        int port = context.getWebServer().getPort();
        assertThat(portOpen(port)).as("the server is listening before close").isTrue();

        Map<String, SmartLifecycle> lifecycles = context.getBeansOfType(SmartLifecycle.class);
        StreamSettlementExecutor executor = context.getBean(StreamSettlementExecutor.class);
        SmartLifecycle drain = lifecycles.get("webServerGracefulShutdown");
        SmartLifecycle serverStop = lifecycles.get("webServerStartStop");
        assertThat(drain).as("Boot registered its graceful-shutdown lifecycle").isNotNull();
        assertThat(serverStop).as("Boot registered its start-stop lifecycle").isNotNull();
        assertThat(executor.getPhase()).isLessThan(serverStop.getPhase()).isLessThan(drain.getPhase());

        List<Boolean> portOpenWhenExecutorStopped = new ArrayList<>();
        context.getBeanFactory().registerSingleton("portProbe", new SmartLifecycle() {
            @Override public void start() { }
            @Override public void stop() { portOpenWhenExecutorStopped.add(portOpen(port)); }
            @Override public boolean isRunning() { return true; }
            @Override public int getPhase() { return executor.getPhase() + 1; }   // stops just before the executor
        });
        List<Integer> lowerPhaseSawOutstanding = new ArrayList<>();
        context.getBeanFactory().registerSingleton("storeLikeProbe", new SmartLifecycle() {   // Redis and the outbound client stop at phase 0
            @Override public void start() { }
            @Override public void stop() { lowerPhaseSawOutstanding.add(executor.outstanding()); }
            @Override public boolean isRunning() { return true; }
            @Override public int getPhase() { return 0; }
        });
        context.close();

        assertThat(STOPPED).containsExactly("drained-request", "settled-during-drain", "executor", "cut-stream-settled");
        assertThat(lowerPhaseSawOutstanding).as("the phase below the executor ran only after the cut stream settled")
                .containsExactly(0);
        assertThat(portOpenWhenExecutorStopped).as("the connector was already closed when the executor's turn came")
                .containsExactly(false);
        assertThat(executor.lateSettlements()).isZero();
        assertThat(executor.abandonedAtShutdown()).isZero();
    }

    private static boolean portOpen(int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 500);
            return true;
        } catch (IOException e) {
            return false;
        }
    }
}
