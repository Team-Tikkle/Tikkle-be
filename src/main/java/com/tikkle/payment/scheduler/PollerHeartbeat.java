package com.tikkle.payment.scheduler;

import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 입금·체결 폴러가 실제로 돌고 있는지 1분마다 로그 한 줄로 남깁니다.
 *
 * <p>폴러는 한 바퀴를 끝낼 때마다 횟수를 올리고, 이 작업이 1분마다 횟수를 읽어 남긴 뒤 0으로 되돌립니다.
 * 운영에서는 CloudWatch Logs 메트릭 필터가 {@code [PollerHeartbeat]}와 {@code deposit=ok}·{@code trade=ok}가 든 줄을 세고,
 * 5분 동안 없으면 경보를 보냅니다(infra/terraform/live/monitoring.tf). 그래서 돌지 않은 폴러는 {@code ok} 대신 {@code stale}로 남깁니다.</p>
 *
 * <p>앱이 죽거나 스케줄러 스레드가 모두 막히면 이 작업도 돌지 못해 줄이 끊기고, 그것도 같은 경보에 걸립니다.
 * 줄 형식을 바꾸면 monitoring.tf 의 필터 패턴도 함께 고칩니다({@code PollerHeartbeatTest}가 둘을 대조합니다).</p>
 */
@Slf4j
@Component
public class PollerHeartbeat {

    private final AtomicInteger depositPolls = new AtomicInteger();
    private final AtomicInteger tradePolls = new AtomicInteger();

    /**
     * 입금 폴러가 한 바퀴를 끝냈음을 기록합니다.
     */
    public void recordDepositPoll() {
        depositPolls.incrementAndGet();
    }

    /**
     * 체결 폴러가 한 바퀴를 끝냈음을 기록합니다.
     */
    public void recordTradePoll() {
        tradePolls.incrementAndGet();
    }

    /**
     * 최근 1분 동안 각 폴러가 몇 번 돌았는지 남기고 횟수를 0으로 되돌립니다.
     * 두 폴러가 모두 돌았으면 INFO, 하나라도 돌지 않았으면 WARN 입니다.
     */
    @Scheduled(fixedRate = 60_000, initialDelay = 60_000)
    public void report() {
        int deposit = depositPolls.getAndSet(0);
        int trade = tradePolls.getAndSet(0);
        String summary = "deposit=" + state(deposit) + "(" + deposit + "회), trade=" + state(trade) + "(" + trade + "회)";

        if (deposit > 0 && trade > 0) {
            log.info("[PollerHeartbeat] 폴러 동작 확인 - {}", summary);
        } else {
            log.warn("[PollerHeartbeat] 최근 1분 동안 돌지 않은 폴러가 있다 - {}", summary);
        }
    }

    private static String state(int polls) {
        return polls > 0 ? "ok" : "stale";
    }
}
