package com.tikkle.payment.scheduler;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 폴러 하트비트 줄을 확인합니다.
 *
 * <p>운영에서는 이 줄을 CloudWatch Logs 메트릭 필터(infra/terraform/live/monitoring.tf)가 세고,
 * 5분 동안 정상 줄이 없으면 경보를 보냅니다. 줄 형식이 필터와 어긋나면 폴러가 멀쩡해도 경보가 계속 울리거나,
 * 반대로 멈춰도 모르게 되므로 필터 패턴과 직접 대조합니다.</p>
 */
@ExtendWith(OutputCaptureExtension.class)
class PollerHeartbeatTest {

    private static final Path MONITORING_TF = Path.of("infra/terraform/live/monitoring.tf");

    private final PollerHeartbeat heartbeat = new PollerHeartbeat();

    @Test
    @DisplayName("두 폴러가 1분 안에 돌았으면 정상 줄을 남긴다")
    void reportsOkWhenBothPollersRan(CapturedOutput output) {
        heartbeat.recordDepositPoll();
        heartbeat.recordDepositPoll();
        heartbeat.recordTradePoll();

        heartbeat.report();

        assertThat(output.getOut()).contains("[PollerHeartbeat]", "deposit=ok(2회)", "trade=ok(1회)");
    }

    @Test
    @DisplayName("돌지 않은 폴러는 ok 가 아닌 stale 로 남겨 그 폴러의 경보 필터에 걸리지 않게 한다")
    void reportsStaleForPollerThatDidNotRun(CapturedOutput output) {
        heartbeat.recordDepositPoll();

        heartbeat.report();

        String out = output.getOut();
        assertThat(out).contains("deposit=ok(1회)", "trade=stale(0회)");
        assertThat(out).doesNotContain("trade=ok");
    }

    @Test
    @DisplayName("보고한 뒤에는 횟수를 0부터 다시 센다")
    void resetsCountsAfterReport(CapturedOutput output) {
        heartbeat.recordDepositPoll();
        heartbeat.recordTradePoll();
        heartbeat.report();

        heartbeat.report();

        assertThat(output.getOut()).contains("deposit=stale(0회)", "trade=stale(0회)");
    }

    @Test
    @DisplayName("정상 줄은 운영 경보 설정의 하트비트 필터 패턴을 모두 만족한다")
    void okLineMatchesMonitoringFilterPatterns(CapturedOutput output) throws IOException {
        List<List<String>> patterns = heartbeatFilterPatterns();
        heartbeat.recordDepositPoll();
        heartbeat.recordTradePoll();

        heartbeat.report();

        String okLine = output.getOut().lines()
                .filter(line -> line.contains("[PollerHeartbeat]"))
                .findFirst()
                .orElseThrow();
        assertThat(patterns).as("monitoring.tf 에서 하트비트 필터를 찾지 못했다").hasSize(2);
        for (List<String> terms : patterns) {
            assertThat(okLine).contains(terms);
        }
    }

    // monitoring.tf 의 pattern = "\"[PollerHeartbeat]\" \"deposit=ok\"" 같은 줄에서 따옴표로 묶인 용어를 꺼낸다
    private List<List<String>> heartbeatFilterPatterns() throws IOException {
        Matcher line = Pattern.compile("pattern\\s*=\\s*\"(.*PollerHeartbeat.*)\"").matcher(Files.readString(MONITORING_TF));
        List<List<String>> patterns = new ArrayList<>();
        while (line.find()) {
            Matcher term = Pattern.compile("\\\\\"([^\\\\]+)\\\\\"").matcher(line.group(1));
            List<String> terms = new ArrayList<>();
            while (term.find()) {
                terms.add(term.group(1));
            }
            patterns.add(terms);
        }
        return patterns;
    }
}
