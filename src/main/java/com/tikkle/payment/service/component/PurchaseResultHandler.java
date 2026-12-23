package com.tikkle.payment.service.component;

import com.tikkle.notification.entity.enums.NotificationType;
import com.tikkle.notification.service.PushNotificationService;
import com.tikkle.payment.entity.enums.PaymentStatus;
import com.tikkle.payment.repository.PollingTarget;
import com.tikkle.payment.sse.SseConnectionManager;
import com.tikkle.upbit.service.UpbitTradeService.TradeResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 입금 폴러와 체결 폴러가 판정한 매수 결과를 기록하고 사용자에게 알리는 컴포넌트입니다.
 *
 * <p>항상 기록을 커밋한 뒤에 알립니다. 먼저 알리면 커밋이 실패했을 때 앱은 완료 화면을 봤는데 기록은 없는 상태가 됩니다.
 * 그래서 호출하는 쪽은 트랜잭션을 열지 않아야 합니다. 기록에 실패하면 예외를 그대로 던지고 아무것도 알리지 않습니다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PurchaseResultHandler {
    private final PurchaseResultRecorder purchaseResultRecorder;
    private final SseConnectionManager sseConnectionManager;
    private final PushNotificationService pushNotificationService;

    /**
     * 체결되지 못하고 끝난 매수를 기록하고 알립니다.
     *
     * @param target 폴러가 읽어 둔 결제 건
     * @param ending 끝난 이유
     * @param reasonValues 사유 문구의 빈자리를 채울 값
     */
    public void end(PollingTarget target, PurchaseEnding ending, Object... reasonValues) {
        String reason = ending.getReason().formatted(reasonValues);
        if (!purchaseResultRecorder.recordEnding(target, ending, reason)) return;

        if (ending.isUnconfirmed()) {
            log.error("[PurchaseResultHandler] 재시도 기한 초과, 결과 확인 불가로 종결 - eventId: {}, 사유: {}", target.eventId(), reason);
        } else {
            log.info("[PurchaseResultHandler] 매수 종료 - eventId: {}, 상태: {} → {}, 사유: {}",
                    target.eventId(), target.status(), ending.getStatus(), reason);
        }

        boolean delivered = sendFinalEvent(target, ending.getSseEvent(), ending.sseData());
        if (!delivered || ending.isUnconfirmed() || isAppUsuallyAway(target)) {
            push(target, ending.getPushType(), ending.getPushBody());
        }
    }

    /**
     * 체결된 매수를 투자 완료로 기록하고 알립니다.
     *
     * @param target 폴러가 읽어 둔 결제 건
     * @param market 매수한 마켓
     * @param coinName 알림에 쓸 코인 이름
     * @param result 체결 수량과 평균 단가
     * @param message SSE 로 보낼 설명
     */
    public void complete(PollingTarget target, String market, String coinName, TradeResult result, String message) {
        if (!purchaseResultRecorder.recordInvestment(target, market, result)) return;
        log.info("[PurchaseResultHandler] 매수 체결 완료 - eventId: {}, market: {}, 수량: {}, uuid: {}",
                target.eventId(), market, result.executedVolume(), result.tradeUuid());

        boolean delivered = sendFinalEvent(target, "SUCCESS", Map.of(
                "status", "SUCCESS",
                "message", message,
                "targetCoinName", coinName,
                "investedVolume", result.executedVolume(),
                "investedPrice", result.executedPrice()));
        if (!delivered || isAppUsuallyAway(target)) {
            push(target, NotificationType.TRADE_SUCCESS, String.format("%s %s개를 매수했어요.",
                    coinName, result.executedVolume().stripTrailingZeros().toPlainString()));
        }
    }

    /**
     * 접수됐지만 아직 체결되지 않은 주문을 기록하고, 체결 폴러가 이어서 추적한다고 알립니다. 결과가 아니므로 푸시는 보내지 않습니다.
     *
     * @param target 폴러가 읽어 둔 결제 건
     * @param tradeUuid 접수된 주문의 uuid
     */
    public void keepTracking(PollingTarget target, String tradeUuid) {
        if (!purchaseResultRecorder.recordAcceptedOrder(target, tradeUuid)) return;
        log.info("[PurchaseResultHandler] 주문 접수, 체결 추적으로 전환 - eventId: {}, uuid: {}", target.eventId(), tradeUuid);

        sendFinalEvent(target, "PENDING_TRADE", Map.of(
                "status", "PENDING_TRADE",
                "message", "주문 접수됨. 5초 내 체결이 확인되지 않아 비동기 추적으로 전환. 스트림 종료되며 최종 결과는 결제 내역 재조회로 확인 필요"));
    }

    private boolean sendFinalEvent(PollingTarget target, String event, Object data) {
        boolean delivered = sseConnectionManager.send(target.eventId(), event, data);
        sseConnectionManager.complete(target.eventId());
        return delivered;
    }

    // 체결을 기다리는 단계에서는 앱이 이미 진행 화면을 떠난 것이 보통이라, SSE 로 전달했더라도 푸시를 함께 보낸다
    private static boolean isAppUsuallyAway(PollingTarget target) {
        return target.status() == PaymentStatus.PENDING_TRADE;
    }

    private void push(PollingTarget target, NotificationType type, String body) {
        pushNotificationService.send(target.userId(), type, body, target.eventId());
    }
}
