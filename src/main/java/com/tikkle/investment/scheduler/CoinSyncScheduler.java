package com.tikkle.investment.scheduler;

import com.tikkle.investment.service.CoinSyncService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 매일 새벽과 서버 기동 시 업비트 마켓(코인) 리스트를 DB와 동기화하는 스케줄러 컴포넌트입니다.
 * 동기화가 실패해도 예외를 밖으로 던지지 않습니다. DB에 이미 있는 코인 메타데이터로 계속 운영하고 다음 실행에서 다시 맞춥니다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CoinSyncScheduler {
    private final CoinSyncService coinSyncService;

    /**
     * 매일 새벽 4시에 업비트 마켓 리스트로 코인 메타데이터(한글/영문명, 상장 여부)를 갱신합니다.
     */
    @Scheduled(cron = "0 0 4 * * *", zone = "Asia/Seoul")
    public void syncCoinMetadata() {
        runSync();
    }

    /**
     * 서버 기동 시 1회 동기화합니다.
     * AI 매크로 유니버스 생성이 코인 메타데이터를 참조하므로 기동 작업 중 먼저 실행되도록 순서를 앞에 둡니다.
     * 이 리스너가 예외를 던지면 기동 자체가 실패해 업비트 장애 중에는 서버가 뜨지 않으므로 실패를 삼킵니다.
     */
    @Order(1)
    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        runSync();
    }

    private void runSync() {
        try {
            coinSyncService.sync();
        } catch (Exception e) {
            log.error("[CoinSyncScheduler] 업비트 마켓 리스트 동기화 실패 - 기존 코인 메타데이터로 계속 운영합니다", e);
        }
    }
}
