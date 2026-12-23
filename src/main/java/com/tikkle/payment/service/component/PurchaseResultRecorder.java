package com.tikkle.payment.service.component;

import com.tikkle.payment.entity.PaymentEvent;
import com.tikkle.payment.entity.enums.PaymentStatus;
import com.tikkle.payment.repository.PaymentEventRepository;
import com.tikkle.payment.repository.PollingTarget;
import com.tikkle.upbit.service.UpbitPortfolioUpdater;
import com.tikkle.upbit.service.UpbitTradeService.TradeResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

/**
 * 승인한 매수의 결과를 원장에 기록하는 컴포넌트입니다.
 * 폴러는 주기를 시작할 때 읽어 둔 값으로 판정하므로, 기록하기 직전에 결제 건의 상태가 그대로인지 다시 확인합니다.
 * 메서드가 돌아오면 커밋이 끝난 것입니다. 상태가 바뀌어 기록하지 않았으면 false 를 돌려줍니다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PurchaseResultRecorder {
    private final PaymentEventRepository paymentEventRepository;
    private final UpbitPortfolioUpdater portfolioUpdater;

    /**
     * 체결되지 못하고 끝난 매수를 기록합니다. 다시 승인할 수 있는 경우에는 승인 대기로 되돌립니다.
     */
    @Transactional
    public boolean recordEnding(PollingTarget target, PurchaseEnding ending, String reason) {
        Optional<PaymentEvent> event = findUnchanged(target);
        event.ifPresent(found -> {
            if (ending.getStatus() == PaymentStatus.PENDING_PURCHASE) {
                found.revertToPendingPurchase(reason);
            } else {
                found.failInvestment(reason);
            }
        });
        return event.isPresent();
    }

    /**
     * 체결된 매수의 보유 수량과 결제 건을 한 트랜잭션에서 저장합니다. 나눠 저장하면 결제 건 기록만 실패했을 때
     * 다음 주기에 같은 체결을 다시 처리하면서 보유 수량을 두 번 더하게 됩니다.
     */
    @Transactional
    public boolean recordInvestment(PollingTarget target, String market, TradeResult result) {
        Optional<PaymentEvent> event = findUnchanged(target);
        event.ifPresent(found -> {
            portfolioUpdater.updatePortfolio(found.getUserId(), market, result);
            found.completeInvestment(result.executedVolume(), result.executedPrice());
        });
        return event.isPresent();
    }

    /**
     * 접수됐지만 아직 체결되지 않은 주문을 기록해 체결 폴러가 이어서 추적하게 합니다.
     */
    @Transactional
    public boolean recordAcceptedOrder(PollingTarget target, String tradeUuid) {
        Optional<PaymentEvent> event = findUnchanged(target);
        event.ifPresent(found -> found.updateToPendingTrade(tradeUuid));
        return event.isPresent();
    }

    private Optional<PaymentEvent> findUnchanged(PollingTarget target) {
        Optional<PaymentEvent> event = paymentEventRepository.findById(target.eventId())
                .filter(found -> found.getStatus() == target.status());
        if (event.isEmpty()) {
            log.warn("[PurchaseResultRecorder] 그 사이 상태가 바뀌었거나 삭제된 결제 건이라 기록하지 않음 - eventId: {}, 읽은 상태: {}",
                    target.eventId(), target.status());
        }
        return event;
    }
}
