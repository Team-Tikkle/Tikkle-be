package com.tikkle.payment.scheduler;

import com.tikkle.notification.entity.enums.NotificationType;
import com.tikkle.notification.service.PushNotificationService;
import com.tikkle.payment.entity.PaymentEvent;
import com.tikkle.payment.repository.PaymentEventRepository;
import com.tikkle.payment.sse.SseConnectionManager;
import com.tikkle.upbit.client.UpbitDepositClient;
import com.tikkle.upbit.dto.response.UpbitDepositResponse;
import com.tikkle.upbit.exception.UpbitDepositInquiryFailedException;
import com.tikkle.upbit.exception.UpbitInvalidKeyException;
import com.tikkle.upbit.exception.UpbitOrderFailedException;
import com.tikkle.upbit.exception.UpbitOrderUnconfirmedException;
import com.tikkle.upbit.service.UpbitPortfolioUpdater;
import com.tikkle.upbit.service.UpbitTradeService;
import com.tikkle.user.entity.LinkedAccount;
import com.tikkle.user.repository.LinkedAccountRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * 업비트 원화 입금 내역을 폴링하여 승인 상태를 업데이트하고 코인 매수를 체결하는 프로세서입니다.
 * 외부 API(입금 내역 조회) 연동 시 발생하는 트랜잭션 병목을 방지하기 위해
 * 데이터 갱신 로직만 별도의 트랜잭션으로 격리하여 실행합니다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class UpbitDepositPollingProcessor {
    private static final String DEFAULT_FALLBACK_MARKET = "KRW-BTC";
    private static final int TIMEOUT_SECONDS = 210;
    // 타임아웃이 지난 뒤에도 입금 상태를 확인하지 못할 때 재시도를 이어가는 시간
    private static final int RETRY_GRACE_SECONDS = 600;

    @Lazy
    @Autowired
    private UpbitDepositPollingProcessor self;

    private final PaymentEventRepository paymentEventRepository;
    private final LinkedAccountRepository linkedAccountRepository;
    private final UpbitDepositClient upbitDepositClient;
    private final UpbitTradeService upbitTradeService;
    private final UpbitPortfolioUpdater portfolioUpdater;
    private final SseConnectionManager sseConnectionManager;
    private final PushNotificationService pushNotificationService;

    public void processEvent(Long eventId) {
        EventInfo info = self.getEventInfo(eventId);
        if (info == null) return;

        LocalDateTime baseTime = info.depositRequestedAt() != null ? info.depositRequestedAt() : info.createdAt();
        LocalDateTime now = LocalDateTime.now();
        boolean expired = baseTime.plusSeconds(TIMEOUT_SECONDS).isBefore(now);
        boolean retryExpired = baseTime.plusSeconds(TIMEOUT_SECONDS + RETRY_GRACE_SECONDS).isBefore(now);
        boolean depositArrived = false;

        try {
            // 계좌 정보가 없으면 입금 상태를 확인할 방법이 없으므로 경과 시간만으로 판단한다
            if (info.account() == null) {
                if (expired) {
                    log.warn("[UpbitDepositPollingProcessor] 입금 대기 타임아웃(계좌 정보 없음) - eventId: {}", eventId);
                    self.handleTimeout(eventId);
                }
                return;
            }

            // 1. 입금 상태 조회 (외부 API - 트랜잭션 없음)
            // 타임아웃 판정보다 먼저 조회한다. 폴링이 다른 작업에 밀려 지연되면 실제로 도착한 입금까지
            // 조회 없이 타임아웃 처리되고, 사용자가 재승인하면 원화가 이중 입금된다.
            log.info("[UpbitDepositPollingProcessor] 업비트 입금 상태 조회 API 폴링 시작 - eventId: {}, depositUuid: {}", eventId, info.depositUuid());
            UpbitDepositResponse response;
            try {
                response = upbitDepositClient.getDepositDetails(
                        info.depositUuid(),
                        info.account().getUpbitAccessKey(),
                        info.account().getUpbitSecretKey()
                );
            } catch (UpbitDepositInquiryFailedException e) {
                // 조회 실패(5xx·429·타임아웃 등)는 입금의 실제 상태를 알 수 없다는 뜻이다. 사용자가 2차 인증을 마치면
                // 원화는 입금되므로 여기서 실패로 확정하지 않고 다음 주기에 다시 조회한다.
                log.error("[UpbitDepositPollingProcessor] 입금 상태 조회 실패 - eventId: {}, expired: {}, retryExpired: {}", eventId, expired, retryExpired, e);
                if (retryExpired) self.handleUnconfirmed(eventId);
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

                String targetMarket = info.targetMarket() != null ? info.targetMarket() : DEFAULT_FALLBACK_MARKET;
                String coinName = info.coinName() != null ? info.coinName() : "코인";
                UpbitTradeService.TradeResult result;
                try {
                    result = upbitTradeService.executeTrade(info.userId(), targetMarket, info.spareChange(), buildOrderIdentifier(eventId));
                } catch (UpbitOrderUnconfirmedException e) {
                    // 주문이 접수됐는지 알 수 없다. 실패로 확정하면 실제로 산 코인을 잃어버리므로 상태를 그대로 두고 다음 주기에
                    // 같은 식별자로 다시 요청한다. 이미 접수됐으면 업비트가 중복으로 거절하고 식별자 조회로 그 주문을 찾는다.
                    log.error("[UpbitDepositPollingProcessor] 매수 주문 접수 여부 확인 실패 - eventId: {}, retryExpired: {}", eventId, retryExpired);
                    if (retryExpired) self.handleOrderUnconfirmed(eventId);
                    return;
                }

                self.handleTradeResult(eventId, result, targetMarket, coinName);
            } else if ("REJECTED".equalsIgnoreCase(response.state())) {
                log.warn("[UpbitDepositPollingProcessor] 입금 거절 - eventId: {}, state: {}", eventId, response.state());
                self.handleDepositFailed(eventId);
            } else if ("CANCELLED".equalsIgnoreCase(response.state())) {
                log.warn("[UpbitDepositPollingProcessor] 입금 취소 - eventId: {}, state: {}", eventId, response.state());
                self.handleDepositCancelled(eventId);
            } else if (expired) {
                // 3. 입금이 도착하지 않은 채 210초가 지났을 때만 타임아웃 처리한다
                log.warn("[UpbitDepositPollingProcessor] 입금 대기 타임아웃 - eventId: {}, state: {}", eventId, response.state());
                self.handleTimeout(eventId);
            } else {
                sseConnectionManager.send(eventId, "PROCESSING", "업비트 입금 2차 인증 대기 중");
            }

        } catch (UpbitInvalidKeyException e) {
            log.error("[UpbitDepositPollingProcessor] 업비트 인증 키 만료/권한 없음 - eventId: {}", eventId);
            self.handleInvalidKeyError(eventId);
        } catch (UpbitOrderFailedException e) {
            log.error("[UpbitDepositPollingProcessor] 업비트 매수 주문 실패 - eventId: {}", eventId, e);
            self.handleTradeFailed(eventId);
        } catch (Exception e) {
            // DB 순단처럼 어디까지 진행됐는지 알 수 없는 오류다. 입금이나 매수가 이미 이뤄졌을 수 있으므로 실패로 확정하지 않고
            // 다음 주기에 처음부터 다시 처리한다. 주문은 같은 식별자로 나가고 체결 반영은 한 트랜잭션이라 두 번 반영되지 않는다.
            log.error("[UpbitDepositPollingProcessor] 폴링 중 에러 발생 - eventId: {}, retryExpired: {}", eventId, retryExpired, e);
            if (!retryExpired) return;
            if (depositArrived) {
                self.handleOrderUnconfirmed(eventId);
            } else {
                self.handleUnconfirmed(eventId);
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

    @Transactional(readOnly = true)
    public EventInfo getEventInfo(Long eventId) {
        PaymentEvent event = paymentEventRepository.findById(eventId).orElse(null);
        if (event == null) return null;

        LinkedAccount account = linkedAccountRepository.findByUserId(event.getUserId()).orElse(null);

        String targetMarket = null;
        String coinName = null;
        if (event.getTargetCoin() != null) {
            targetMarket = event.getTargetCoin().getMarket();
            coinName = event.getTargetCoin().getKoreanName();
        }

        return new EventInfo(
            event.getUserId(),
            event.getDepositUuid(),
            event.getDepositRequestedAt(),
            event.getCreatedAt(),
            account,
            targetMarket,
            coinName,
            event.getSpareChange()
        );
    }

    @Transactional
    public void handleTimeout(Long eventId) {
        PaymentEvent event = paymentEventRepository.findById(eventId).orElse(null);
        if (event != null) {
            event.revertToPendingPurchase("업비트 입금 2차 인증 미완료로 타임아웃(210초). PENDING_PURCHASE로 복구");
        }
        boolean delivered = sseConnectionManager.send(eventId, "TIMEOUT", "업비트 2차 인증 미완료로 입금 대기 타임아웃(210초). 결제 건은 PENDING_PURCHASE로 복구되어 재승인 가능");
        sseConnectionManager.complete(eventId);

        if (!delivered) {
            notifyByFcm(eventId, NotificationType.DEPOSIT_TIMEOUT,
                    "2차 인증 시간이 지나 투자가 승인 대기 상태로 돌아갔어요. 다시 승인해 주세요.");
        }
    }

    /**
     * 매수 주문의 결과를 기록합니다.
     * 체결된 경우 보유 수량과 결제 건을 한 트랜잭션에서 저장합니다. 나눠 저장하면 결제 건 기록만 실패했을 때
     * 다음 주기에 같은 체결을 다시 처리하면서 보유 수량을 두 번 더하게 됩니다.
     */
    @Transactional
    public void handleTradeResult(Long eventId, UpbitTradeService.TradeResult result, String market, String coinName) {
        PaymentEvent event = paymentEventRepository.findById(eventId).orElse(null);
        if (event == null) return;

        if (result.isPending()) {
            event.updateToPendingTrade(result.tradeUuid());
            Map<String, Object> pendingData = Map.of(
                    "status", "PENDING_TRADE",
                    "message", "주문 접수됨. 5초 내 체결이 확인되지 않아 비동기 추적으로 전환. 스트림 종료되며 최종 결과는 결제 내역 재조회로 확인 필요"
            );
            sseConnectionManager.send(eventId, "PENDING_TRADE", pendingData);
            sseConnectionManager.complete(eventId);
        } else {
            portfolioUpdater.updatePortfolio(event.getUserId(), market, result);
            event.completeInvestment(result.executedVolume(), result.executedPrice());

            Map<String, Object> successData = Map.of(
                    "status", "SUCCESS",
                    "message", "시장가 매수 체결 완료",
                    "targetCoinName", coinName,
                    "investedVolume", result.executedVolume(),
                    "investedPrice", result.executedPrice()
            );
            // 2차 인증 직후 체결되는 구간이라 사용자는 대개 카카오·네이버 앱에 있고 SSE는 끊겨 있다.
            boolean delivered = sseConnectionManager.send(eventId, "SUCCESS", successData);
            sseConnectionManager.complete(eventId);

            if (!delivered) {
                notifyByFcm(eventId, NotificationType.TRADE_SUCCESS, String.format("%s %s개를 매수했어요.",
                        coinName, result.executedVolume().stripTrailingZeros().toPlainString()));
            }
        }
    }

    /**
     * 업비트에서 취소된 입금을 승인 대기로 되돌립니다.
     * 취소된 입금은 원화가 움직이지 않으므로 다시 승인해도 이중 입금이 되지 않습니다.
     */
    @Transactional
    public void handleDepositCancelled(Long eventId) {
        PaymentEvent event = paymentEventRepository.findById(eventId).orElse(null);
        if (event != null) {
            event.revertToPendingPurchase("업비트 입금 취소(deposit state=CANCELLED). PENDING_PURCHASE로 복구");
        }
        // 앱에는 2차 인증 시간 초과와 같은 "다시 승인할 수 있음" 화면이 필요하므로 같은 이벤트로 알린다
        boolean delivered = sseConnectionManager.send(eventId, "TIMEOUT", "업비트 입금이 취소됨. 결제 건은 PENDING_PURCHASE로 복구되어 재승인 가능");
        sseConnectionManager.complete(eventId);

        if (!delivered) {
            notifyByFcm(eventId, NotificationType.DEPOSIT_FAILED,
                    "업비트 입금이 취소되어 승인 대기 상태로 돌아갔어요. 출금된 금액은 없으며 다시 승인할 수 있어요.");
        }
    }

    @Transactional
    public void handleDepositFailed(Long eventId) {
        // SSE로 실제 전달됐으면(사용자가 화면 대기 중) FCM은 억제한다.
        recordFailure(eventId, "업비트 입금 거절(deposit state=REJECTED)");
        Map<String, Object> failData = Map.of(
                "status", "DEPOSIT_FAILED",
                "message", "업비트 원화 입금이 거절됨. 출금된 원화 없음"
        );
        boolean delivered = sseConnectionManager.send(eventId, "DEPOSIT_FAILED", failData);
        sseConnectionManager.complete(eventId);

        if (!delivered) {
            notifyByFcm(eventId, NotificationType.DEPOSIT_FAILED,
                    "업비트 원화 입금이 거절되어 투자를 진행하지 못했어요. 출금된 금액은 없습니다.");
        }
    }

    @Transactional
    public void handleTradeFailed(Long eventId) {
        recordFailure(eventId, "업비트 매수 주문 접수 실패. 입금된 원화는 업비트 계좌에 잔류");
        Map<String, Object> errorData = Map.of(
                "status", "TRADE_FAILED",
                "message", "업비트 매수 주문 접수 실패. 입금된 원화는 업비트 계좌에 잔류"
        );
        boolean delivered = sseConnectionManager.send(eventId, "TRADE_FAILED", errorData);
        sseConnectionManager.complete(eventId);

        if (!delivered) {
            notifyByFcm(eventId, NotificationType.TRADE_FAILED,
                    "매수 주문이 접수되지 못했어요. 입금된 원화는 업비트 계좌에 있습니다.");
        }
    }

    /**
     * 재시도 기한이 지나도록 입금 상태를 확인하지 못한 건을 종결합니다.
     * 사용자가 2차 인증을 마쳤는지 알 수 없으므로 원화의 위치를 단정하지 않고 업비트에서 확인하도록 안내합니다.
     * 승인 대기로 되돌리지 않는 것은, 입금이 실제로 이뤄졌다면 재승인이 이중 입금이 되기 때문입니다.
     */
    @Transactional
    public void handleUnconfirmed(Long eventId) {
        log.error("[UpbitDepositPollingProcessor] 재시도 기한 초과, 입금 상태 확인 불가로 종결 - eventId: {}", eventId);
        recordFailure(eventId, "입금 상태를 확인하지 못해 종결. 2차 인증을 마쳤다면 원화가 업비트에 입금됐을 수 있음");
        Map<String, Object> errorData = Map.of(
                "status", "FAILED",
                "message", "입금 상태를 확인하지 못해 종결. 업비트에서 입금 내역 확인 필요"
        );
        sseConnectionManager.send(eventId, "FAILED", errorData);
        sseConnectionManager.complete(eventId);

        // 일반 실패 화면에는 입금 내역을 확인하라는 안내가 없으므로, SSE 전달 여부와 무관하게 푸시로 알린다.
        notifyByFcm(eventId, NotificationType.DEPOSIT_FAILED,
                "입금 여부를 확인하지 못해 투자를 중단했어요. 2차 인증을 마쳤다면 업비트에서 입금 내역을 확인해 주세요.");
    }

    /**
     * 재시도 기한이 지나도록 매수 주문이 접수됐는지 확인하지 못한 건을 종결합니다.
     * 코인을 샀는지 원화가 남았는지 알 수 없으므로 원화의 위치를 단정하지 않고 업비트에서 확인하도록 안내합니다.
     */
    @Transactional
    public void handleOrderUnconfirmed(Long eventId) {
        log.error("[UpbitDepositPollingProcessor] 재시도 기한 초과, 매수 주문 결과 확인 불가로 종결 - eventId: {}", eventId);
        recordFailure(eventId, "매수 주문 결과를 확인하지 못해 종결. 체결됐거나 원화가 업비트 계좌에 남아 있을 수 있음");
        String body = "매수 결과를 확인하지 못했어요. 업비트 앱에서 주문 내역을 확인해 주세요.";
        Map<String, Object> errorData = Map.of(
                "status", "FAILED",
                "message", body
        );
        sseConnectionManager.send(eventId, "FAILED", errorData);
        sseConnectionManager.complete(eventId);

        // 일반 실패 화면에는 주문 내역을 확인하라는 안내가 없으므로, SSE 전달 여부와 무관하게 푸시로 알린다.
        notifyByFcm(eventId, NotificationType.TRADE_FAILED, body);
    }

    @Transactional
    public void handleInvalidKeyError(Long eventId) {
        recordFailure(eventId, "업비트 API 키 만료 또는 권한 부족(401/403)");
        Map<String, Object> errorData = Map.of(
                "status", "UPBIT_INVALID_KEY",
                "message", "업비트 API 키 만료 또는 권한 부족(401/403). 재연동 필요"
        );
        boolean delivered = sseConnectionManager.send(eventId, "UPBIT_INVALID_KEY", errorData);
        sseConnectionManager.complete(eventId);

        if (!delivered) {
            notifyByFcm(eventId, NotificationType.UPBIT_INVALID_KEY,
                    "투자를 계속하려면 업비트 API 키를 다시 연동해 주세요.");
        }
    }

    // 실패 기록은 호출한 처리 메서드의 트랜잭션 안에서 한다. 새 트랜잭션을 열면 DB 연결을 하나 더 쓴다
    private void recordFailure(Long eventId, String reason) {
        paymentEventRepository.findById(eventId).ifPresent(event -> event.failInvestment(reason));
    }

    /**
     * 결제 이벤트의 소유 유저에게 FCM 결과 알림을 발송합니다.
     * SSE가 끊긴 뒤(앱 이탈) 도착하는 결과를 실제로 전달하는 경로입니다.
     */
    private void notifyByFcm(Long eventId, NotificationType type, String body) {
        PaymentEvent event = paymentEventRepository.findById(eventId).orElse(null);
        if (event != null) {
            pushNotificationService.send(event.getUserId(), type, body, eventId);
        }
    }

    public record EventInfo(
        Long userId,
        String depositUuid,
        LocalDateTime depositRequestedAt,
        LocalDateTime createdAt,
        LinkedAccount account,
        String targetMarket,
        String coinName,
        Integer spareChange
    ) {}
}