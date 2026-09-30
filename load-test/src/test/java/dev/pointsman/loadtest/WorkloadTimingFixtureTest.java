package dev.pointsman.loadtest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.concurrent.atomic.AtomicLong;
import static org.assertj.core.api.Assertions.*;

/** Cross-language evidence fixture written by the real receipt and CSV writer, with no HTTP. */
class WorkloadTimingFixtureTest {
    @Test void exportRealWriterReceiptWithRetainedLateClient(@TempDir Path temporary) throws Exception {
        String destination=System.getProperty("pointsman.observation.fixture-dir");
        Path dir=destination==null?temporary:Path.of(destination);
        Files.createDirectories(dir);
        String hash=System.getProperty("pointsman.observation.policy-sha256", "0".repeat(64));
        AtomicLong nano=new AtomicLong();AtomicLong wall=new AtomicLong(1_000_000);
        var timing=new WorkloadTiming(dir.resolve("workload-timing.json"),"java-fixture",600_000,hash,wall::get,nano::get);
        Path csv=dir.resolve("client-outcomes.csv");
        SoakScenario.OutcomeLog.close();SoakScenario.OutcomeLog.resetForTest();SoakScenario.OutcomeLog.openAt(csv);
        try {
            nano.set(5_000_000);wall.set(1_000_005);var first=timing.tick();
            SoakScenario.OutcomeLog.record("lts-java-fixture-syn-A-1,syn,MEASURED,A,1000010,5,200,(none),yes,MISS,0,no,no,10"
                    +timing.columns(first,10_000_000)+","+java.util.UUID.randomUUID());
            nano.set(599_999_000_000L);wall.set(1_599_999);var last=timing.tick();
            SoakScenario.OutcomeLog.record("lts-java-fixture-syn-B-2,syn,MEASURED,B,1600005,5,200,(none),yes,MISS,0,no,no,10"
                    +timing.columns(last,600_005_000_000L)+",");
            nano.set(600_000_000_000L);wall.set(1_600_000);timing.tickerStopped(2);
            nano.set(600_020_000_000L);wall.set(1_600_020);timing.clientsDrained(2,2,0);
            SoakScenario.OutcomeLog.close();
            nano.set(600_100_000_000L);wall.set(1_600_100);
            assertThat(timing.finish(true,SoakScenario.OutcomeLog.problem(),csv)).isTrue();
            for (String row:Files.readAllLines(csv)) assertThat(row.split(",",-1)).hasSize(18);   // capture v2
        } finally { SoakScenario.OutcomeLog.close();SoakScenario.OutcomeLog.resetForTest(); }
    }
}
