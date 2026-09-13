package dev.pointsman.gateway.testkit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.assertj.core.api.Assertions.assertThat;

class EstateReportGuardTest {
    @TempDir Path reports;

    private record Result(int exit, String output) { }

    private Result guard(int expected, int maxSkipped) throws Exception {
        var builder = new ProcessBuilder("bash", "../scripts/estate-skip-guard.sh",
                reports.toString(), Integer.toString(maxSkipped), "", Integer.toString(expected))
                .redirectErrorStream(true);
        builder.environment().put("JAVA_HOME", System.getProperty("java.home"));
        var process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        return new Result(process.waitFor(), output);
    }

    @Test
    void countsActualCasesAndOutcomesInsteadOfStaleHeadersOrCapturedMarkup() throws Exception {
        Files.writeString(reports.resolve("TEST-nested.xml"), """
                <testsuite tests="4" skipped="0">
                  <testcase classname="A" name="one"/>
                  <testcase classname="B" name="one"/>
                  <testcase classname="A" name="two"/>
                  <testcase classname="B" name="two"/>
                  <testcase classname="A" name="three"/>
                  <testcase classname="B" name="three"/>
                  <testcase classname="B" name="four"><skipped/></testcase>
                  <system-out><![CDATA[<testcase name="not-a-test"/><skipped/>]]></system-out>
                </testsuite>
                """);
        assertThat(guard(7, 1).exit()).isZero();
        var refused = guard(7, 0);
        assertThat(refused.exit()).isNotZero();
        assertThat(refused.output()).contains("1 tests skipped");
        Files.writeString(reports.resolve("TEST-nested.xml"), """
                <testsuite tests="2" failures="0" errors="0">
                  <testcase name="failed"><failure>failed assertion</failure></testcase>
                  <testcase name="errored"><error>unexpected exception</error></testcase>
                </testsuite>
                """);
        var hiddenFailures = guard(2, 0);
        assertThat(hiddenFailures.exit()).isNotZero();
        assertThat(hiddenFailures.output()).contains("1 failures and 1 errors in case records");
    }

    @Test
    void malformedReportsCannotProduceAGreenGate() throws Exception {
        Files.writeString(reports.resolve("TEST-broken.xml"), "<testsuite><testcase>");
        var result = guard(1, 0);
        assertThat(result.exit()).isNotZero();
        assertThat(result.output()).contains("reports could not be counted");
    }

    @Test
    void inflatedHeadersAndMissingReportsCannotStandInForExecutedCases() throws Exception {
        assertThat(guard(7, 0).exit()).isNotZero();
        Files.writeString(reports.resolve("TEST-empty.xml"), "<testsuite tests=\"7\"/>");
        var result = guard(7, 0);
        assertThat(result.exit()).isNotZero();
        assertThat(result.output()).contains("0 tests ran, expected 7");
    }
}
