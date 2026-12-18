package com.tikkle.payment.scheduler;

import com.tikkle.payment.service.OrderApprovalService;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 24시간이 경과한 매수 대기 건을 만료 처리하는 스케줄러입니다.
 */
@Component
@RequiredArgsConstructor
public class PendingOrderExpirationScheduler {
    private final OrderApprovalService orderApprovalService;

    @Scheduled(cron = "0 0 * * * *") // 매시간 정각마다 실행
    public void expireOldPendingOrders() {
        orderApprovalService.expireStalePendingOrders();
    }
}
