package com.tikkle.payment.scheduler;

import com.tikkle.global.util.AES256Converter;
import com.tikkle.payment.repository.PollingTarget;
import com.tikkle.payment.service.component.PurchaseEnding;
import com.tikkle.payment.service.component.PurchaseResultHandler;
import com.tikkle.upbit.client.UpbitOrderClient;
import com.tikkle.upbit.dto.response.UpbitOrderResponse;
import com.tikkle.upbit.service.UpbitTradeService.TradeResult;
import com.tikkle.upbit.exception.UpbitInvalidKeyException;
import com.tikkle.upbit.exception.UpbitOrderCancelFailedException;
import com.tikkle.upbit.exception.UpbitOrderInquiryFailedException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.Optional;

/**
 * 업비트 매수 주문 상태를 폴링하여 체결 결과를 판정하는 프로세서입니다.
 * 업비트 응답을 기다리는 동안 DB 연결을 쥐지 않도록 여기서는 트랜잭션을 열지 않습니다.
 * 판정한 결과를 기록하고 알리는 일은 {@link PurchaseResultHandler}가 합니다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class UpbitTradePollingProcessor {
    private static final int TIMEOUT_MINUTES = 10;
    // 타임아웃이 지난 뒤에도 주문 상태를 확인하지 못할 때 재시도를 이어가는 시간
    private static final int RETRY_GRACE_MINUTES = 10;

    private final UpbitOrderClient upbitOrderClient;
    private final PurchaseResultHandler purchaseResultHandler;
    private final AES256Converter aes256Converter;

    /**
     * 체결 대기 한 건의 주문 상태를 조회하고 결과를 처리합니다.
     *
     * <p>판정은 항상 주문 상태 조회 결과로 합니다. 타임아웃(10분)은 아직 체결되지 않은 주문을 취소하는 시점일 뿐이므로,
     * 타임아웃이 지난 뒤에 발견한 주문도 이미 체결됐으면 체결로 반영합니다.
     * 조회나 취소가 실패하면 주문의 실제 상태를 알 수 없으므로 실패로 확정하지 않고 다음 주기에 다시 시도합니다.
     * 타임아웃 뒤 10분이 더 지나도록 확인되지 않으면 확인 불가로 종결합니다.
     *
     * @param target 주기를 시작할 때 읽어 둔 결제 건
     */
    public void process(PollingTarget target) {
        Long eventId = target.eventId();
        if (!target.hasUpbitKey()) {
            log.warn("[UpbitTradePollingProcessor] LinkedAccount가 존재하지 않습니다 - eventId: {}, userId: {}", eventId, target.userId());
            return;
        }

        String accessKey = aes256Converter.convertToEntityAttribute(target.encryptedAccessKey());
        String secretKey = aes256Converter.convertToEntityAttribute(target.encryptedSecretKey());

        LocalDateTime baseTime = target.tradeRequestedAt() != null ? target.tradeRequestedAt() : target.createdAt();
        LocalDateTime now = LocalDateTime.now();
        boolean timedOut = baseTime.plusMinutes(TIMEOUT_MINUTES).isBefore(now);
        boolean retryExpired = baseTime.plusMinutes(TIMEOUT_MINUTES + RETRY_GRACE_MINUTES).isBefore(now);

        try {
            // 1. 주문 상태 조회 (트랜잭션 없음)
            log.info("[UpbitTradePollingProcessor] 업비트 주문 상태 조회 API 폴링 시작 - eventId: {}, tradeUuid: {}", eventId, target.tradeUuid());
            UpbitOrderResponse orderDetails = upbitOrderClient.getOrderDetails(target.tradeUuid(), accessKey, secretKey);
            log.info("[UpbitTradePollingProcessor] 업비트 주문 상태 조회 API 응답 수신 - eventId: {}, state: {}", eventId, orderDetails.state());

            // 2. 시장가 매수는 부분 체결 후 잔량이 cancel 되는 것이 정상 흐름이므로 done/cancel 모두 체결 확인 대상이다
            if (orderDetails.isClosed()) {
                settle(target, orderDetails);
                return;
            }

            // 3. 아직 체결되지 않았고 타임아웃 전이면 다음 주기에 다시 조회한다
            if (!timedOut) return;

            // 4. 체결되지 않은 채 타임아웃이 지났으면 주문을 취소하고, 그 사이 체결된 분량이 있는지 다시 조회한다
            log.warn("[UpbitTradePollingProcessor] 매수 대기 타임아웃(10분), 주문 취소 요청 - eventId: {}, uuid: {}", eventId, target.tradeUuid());
            upbitOrderClient.cancelOrder(target.tradeUuid(), accessKey, secretKey);

            UpbitOrderResponse cancelledOrder = upbitOrderClient.getOrderDetails(target.tradeUuid(), accessKey, secretKey);
            if (!cancelledOrder.isClosed()) {
                log.info("[UpbitTradePollingProcessor] 주문 취소가 아직 반영되지 않음 - eventId: {}, state: {}", eventId, cancelledOrder.state());
                if (retryExpired) purchaseResultHandler.end(target, PurchaseEnding.EXECUTION_UNCONFIRMED);
                return;
            }

            if (TradeResult.ofFills(target.tradeUuid(), cancelledOrder.trades()).isPresent()) {
                settle(target, cancelledOrder);
            } else {
                purchaseResultHandler.end(target, PurchaseEnding.ORDER_TIMEOUT);
            }
        } catch (UpbitInvalidKeyException e) {
            log.error("[UpbitTradePollingProcessor] 업비트 인증 키 만료/권한 없음 - eventId: {}", eventId);
            purchaseResultHandler.end(target, PurchaseEnding.INVALID_KEY);
        } catch (UpbitOrderInquiryFailedException | UpbitOrderCancelFailedException e) {
            log.error("[UpbitTradePollingProcessor] 주문 상태 확인 실패 - eventId: {}, timedOut: {}, retryExpired: {}", eventId, timedOut, retryExpired, e);
            if (retryExpired) purchaseResultHandler.end(target, PurchaseEnding.EXECUTION_UNCONFIRMED);
        }
    }

    /**
     * 끝난(done/cancel) 주문의 실제 체결량을 확인해 투자 완료 또는 실패로 확정합니다.
     * cancel 이어도 부분 체결분이 있으면 코인이 실제로 매수된 것이므로 반드시 원장에 반영해야 합니다.
     */
    private void settle(PollingTarget target, UpbitOrderResponse order) {
        if (target.market() == null || target.coinName() == null) {
            log.error("[UpbitTradePollingProcessor] targetCoin 정보 누락 - eventId: {}", target.eventId());
            purchaseResultHandler.end(target, PurchaseEnding.COIN_MISSING);
            return;
        }

        Optional<TradeResult> filled = TradeResult.ofFills(target.tradeUuid(), order.trades());
        if (filled.isEmpty()) {
            log.warn("[UpbitTradePollingProcessor] 주문 종료(state={}) 이나 체결 수량 0 - eventId: {}", order.state(), target.eventId());
            purchaseResultHandler.end(target, PurchaseEnding.ORDER_NOT_FILLED, order.state());
            return;
        }
        purchaseResultHandler.complete(target, target.market(), target.coinName(), filled.get(), "지연 체결 완료(state=" + order.state() + ")");
    }
}
