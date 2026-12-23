package com.tikkle.payment.scheduler;

import com.tikkle.global.util.AES256Converter;
import com.tikkle.payment.repository.PollingTarget;
import com.tikkle.payment.service.component.PurchaseEnding;
import com.tikkle.payment.service.component.PurchaseResultHandler;
import com.tikkle.payment.sse.SseConnectionManager;
import com.tikkle.upbit.client.UpbitDepositClient;
import com.tikkle.upbit.dto.response.UpbitDepositResponse;
import com.tikkle.upbit.exception.UpbitDepositInquiryFailedException;
import com.tikkle.upbit.exception.UpbitInvalidKeyException;
import com.tikkle.upbit.exception.UpbitOrderFailedException;
import com.tikkle.upbit.exception.UpbitOrderUnconfirmedException;
import com.tikkle.upbit.service.UpbitTradeService;
import com.tikkle.upbit.service.UpbitTradeService.TradeResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * 업비트 원화 입금 내역을 폴링하여 입금 결과를 판정하고, 입금이 도착하면 코인을 매수하는 프로세서입니다.
 * 업비트 응답을 기다리는 동안 DB 연결을 쥐지 않도록 여기서는 트랜잭션을 열지 않습니다.
 * 판정한 결과를 기록하고 알리는 일은 {@link PurchaseResultHandler}가 합니다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class UpbitDepositPollingProcessor {
    private static final String DEFAULT_FALLBACK_MARKET = "KRW-BTC";
    private static final int TIMEOUT_SECONDS = 210;
    // 타임아웃이 지난 뒤에도 입금 상태를 확인하지 못할 때 재시도를 이어가는 시간
    private static final int RETRY_GRACE_SECONDS = 600;

    private final UpbitDepositClient upbitDepositClient;
    private final UpbitTradeService upbitTradeService;
    private final PurchaseResultHandler purchaseResultHandler;
    private final SseConnectionManager sseConnectionManager;
    private final AES256Converter aes256Converter;

    /**
     * 입금 대기 한 건의 입금 상태를 조회하고 결과를 처리합니다.
     *
     * @param target 주기를 시작할 때 읽어 둔 결제 건
     */
    public void process(PollingTarget target) {
        Long eventId = target.eventId();
        String accessKey = aes256Converter.convertToEntityAttribute(target.encryptedAccessKey());
        String secretKey = aes256Converter.convertToEntityAttribute(target.encryptedSecretKey());

        LocalDateTime baseTime = target.depositRequestedAt() != null ? target.depositRequestedAt() : target.createdAt();
        LocalDateTime now = LocalDateTime.now();
        boolean expired = baseTime.plusSeconds(TIMEOUT_SECONDS).isBefore(now);
        boolean retryExpired = baseTime.plusSeconds(TIMEOUT_SECONDS + RETRY_GRACE_SECONDS).isBefore(now);
        boolean depositArrived = false;

        try {
            // 계좌 정보가 없으면 입금 상태를 확인할 방법이 없으므로 경과 시간만으로 판단한다
            if (!target.hasUpbitKey()) {
                if (expired) {
                    log.warn("[UpbitDepositPollingProcessor] 입금 대기 타임아웃(계좌 정보 없음) - eventId: {}", eventId);
                    purchaseResultHandler.end(target, PurchaseEnding.DEPOSIT_TIMEOUT);
                }
                return;
            }

            // 1. 입금 상태 조회 (외부 API - 트랜잭션 없음)
            // 타임아웃 판정보다 먼저 조회한다. 폴링이 다른 작업에 밀려 지연되면 실제로 도착한 입금까지
            // 조회 없이 타임아웃 처리되고, 사용자가 재승인하면 원화가 이중 입금된다.
            log.info("[UpbitDepositPollingProcessor] 업비트 입금 상태 조회 API 폴링 시작 - eventId: {}, depositUuid: {}", eventId, target.depositUuid());
            UpbitDepositResponse response;
            try {
                response = upbitDepositClient.getDepositDetails(target.depositUuid(), accessKey, secretKey);
            } catch (UpbitDepositInquiryFailedException e) {
                // 조회 실패(5xx·429·타임아웃 등)는 입금의 실제 상태를 알 수 없다는 뜻이다. 사용자가 2차 인증을 마치면
                // 원화는 입금되므로 여기서 실패로 확정하지 않고 다음 주기에 다시 조회한다.
                log.error("[UpbitDepositPollingProcessor] 입금 상태 조회 실패 - eventId: {}, expired: {}, retryExpired: {}", eventId, expired, retryExpired, e);
                if (retryExpired) purchaseResultHandler.end(target, PurchaseEnding.DEPOSIT_UNCONFIRMED);
                return;
            }
            log.info("[UpbitDepositPollingProcessor] 업비트 입금 상태 조회 API 응답 수신 - eventId: {}, state: {}", eventId, response.state());

            // 2. 상태가 ACCEPTED 인 경우 매수 체결 진행. 경과 시간과 무관하게 입금이 도착했으면 진행한다
            if ("ACCEPTED".equalsIgnoreCase(response.state())) {
                depositArrived = true;
                if (expired) {
                    log.warn("[UpbitDepositPollingProcessor] 타임아웃 경과 후 입금 도착 확인, 매수 진행 - eventId: {}", eventId);
                }
                log.info("[UpbitDepositPollingProcessor] 입금 완료 확인, 매수 진행 - eventId: {}", eventId);

                String targetMarket = target.market() != null ? target.market() : DEFAULT_FALLBACK_MARKET;
                String coinName = target.coinName() != null ? target.coinName() : "코인";
                TradeResult result;
                try {
                    result = upbitTradeService.executeTrade(target.userId(), targetMarket, target.spareChange(), buildOrderIdentifier(eventId));
                } catch (UpbitOrderUnconfirmedException e) {
                    // 주문이 접수됐는지 알 수 없다. 실패로 확정하면 실제로 산 코인을 잃어버리므로 상태를 그대로 두고 다음 주기에
                    // 같은 식별자로 다시 요청한다. 이미 접수됐으면 업비트가 중복으로 거절하고 식별자 조회로 그 주문을 찾는다.
                    log.error("[UpbitDepositPollingProcessor] 매수 주문 접수 여부 확인 실패 - eventId: {}, retryExpired: {}", eventId, retryExpired);
                    if (retryExpired) purchaseResultHandler.end(target, PurchaseEnding.ORDER_UNCONFIRMED);
                    return;
                }

                if (result.isPending()) {
                    purchaseResultHandler.keepTracking(target, result.tradeUuid());
                } else {
                    purchaseResultHandler.complete(target, targetMarket, coinName, result, "시장가 매수 체결 완료");
                }
            } else if ("REJECTED".equalsIgnoreCase(response.state())) {
                log.warn("[UpbitDepositPollingProcessor] 입금 거절 - eventId: {}, state: {}", eventId, response.state());
                purchaseResultHandler.end(target, PurchaseEnding.DEPOSIT_REJECTED);
            } else if ("CANCELLED".equalsIgnoreCase(response.state())) {
                log.warn("[UpbitDepositPollingProcessor] 입금 취소 - eventId: {}, state: {}", eventId, response.state());
                purchaseResultHandler.end(target, PurchaseEnding.DEPOSIT_CANCELLED);
            } else if (expired) {
                // 3. 입금이 도착하지 않은 채 210초가 지났을 때만 타임아웃 처리한다
                log.warn("[UpbitDepositPollingProcessor] 입금 대기 타임아웃 - eventId: {}, state: {}", eventId, response.state());
                purchaseResultHandler.end(target, PurchaseEnding.DEPOSIT_TIMEOUT);
            } else {
                sseConnectionManager.send(eventId, "PROCESSING", "업비트 입금 2차 인증 대기 중");
            }

        } catch (UpbitInvalidKeyException e) {
            log.error("[UpbitDepositPollingProcessor] 업비트 인증 키 만료/권한 없음 - eventId: {}", eventId);
            purchaseResultHandler.end(target, PurchaseEnding.INVALID_KEY);
        } catch (UpbitOrderFailedException e) {
            log.error("[UpbitDepositPollingProcessor] 업비트 매수 주문 실패 - eventId: {}", eventId, e);
            purchaseResultHandler.end(target, PurchaseEnding.ORDER_REJECTED);
        } catch (Exception e) {
            // DB 순단처럼 어디까지 진행됐는지 알 수 없는 오류다. 입금이나 매수가 이미 이뤄졌을 수 있으므로 실패로 확정하지 않고
            // 다음 주기에 처음부터 다시 처리한다. 주문은 같은 식별자로 나가고 체결 반영은 한 트랜잭션이라 두 번 반영되지 않는다.
            log.error("[UpbitDepositPollingProcessor] 폴링 중 에러 발생 - eventId: {}, retryExpired: {}", eventId, retryExpired, e);
            if (!retryExpired) return;
            if (depositArrived) {
                purchaseResultHandler.end(target, PurchaseEnding.ORDER_UNCONFIRMED);
            } else {
                purchaseResultHandler.end(target, PurchaseEnding.DEPOSIT_UNCONFIRMED);
            }
        }
    }

    /**
     * 결제 이벤트당 고정된 주문 멱등 식별자를 만듭니다.
     * 동일 결제 건에 대한 재시도가 업비트에 중복 주문으로 접수되지 않도록 보장합니다.
     */
    private String buildOrderIdentifier(Long eventId) {
        return "tikkle-" + eventId;
    }
}
