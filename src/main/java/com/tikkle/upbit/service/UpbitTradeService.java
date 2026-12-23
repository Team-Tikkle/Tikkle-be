package com.tikkle.upbit.service;

import com.tikkle.global.exception.CustomException;
import com.tikkle.upbit.client.UpbitOrderClient;
import com.tikkle.upbit.dto.response.UpbitOrderResponse;
import com.tikkle.upbit.dto.response.UpbitOrderResponse.UpbitTrade;
import com.tikkle.upbit.exception.UpbitInvalidKeyException;
import com.tikkle.upbit.exception.UpbitOrderFailedException;
import com.tikkle.upbit.exception.UpbitOrderInquiryFailedException;
import com.tikkle.upbit.exception.UpbitOrderUnconfirmedException;
import com.tikkle.user.entity.LinkedAccount;
import com.tikkle.user.exception.LinkedAccountNotFoundException;
import com.tikkle.user.repository.LinkedAccountRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Optional;

/**
 * 사용자의 증권 계좌 정보를 이용하여 업비트 시장가 매수를 수행하는 서비스입니다.
 * 주문 접수와 체결 확인을 담당하며, 결과를 원장에 기록하는 일은 호출부가 합니다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UpbitTradeService {

    private static final BigDecimal FEE_MULTIPLIER = new BigDecimal("1.0005");
    private static final int EXECUTION_POLL_ATTEMPTS = 10;
    private static final long EXECUTION_POLL_INTERVAL_MS = 500L;

    private final UpbitOrderClient upbitOrderClient;
    private final LinkedAccountRepository linkedAccountRepository;

    /**
     * 트레이딩 체결 결과를 담는 레코드
     */
    public record TradeResult(BigDecimal executedPrice, BigDecimal executedVolume, String tradeUuid, boolean isPending) {
        private static final int PRICE_SCALE = 4;

        /**
         * 접수됐지만 아직 체결을 확인하지 못한 주문입니다. 호출부가 이어서 추적해야 합니다.
         */
        public static TradeResult pending(String tradeUuid) {
            return new TradeResult(null, null, tradeUuid, true);
        }

        /**
         * 끝난 주문의 개별 체결을 합산해 수량과 가중 평균 단가를 구합니다. 체결된 수량이 없으면 비어 있습니다.
         */
        public static Optional<TradeResult> ofFills(String tradeUuid, List<UpbitTrade> trades) {
            if (trades == null) return Optional.empty();

            BigDecimal totalVolume = BigDecimal.ZERO;
            BigDecimal totalFunds = BigDecimal.ZERO;
            for (UpbitTrade trade : trades) {
                totalVolume = totalVolume.add(trade.volume() != null ? new BigDecimal(trade.volume()) : BigDecimal.ZERO);
                totalFunds = totalFunds.add(trade.funds() != null ? new BigDecimal(trade.funds()) : BigDecimal.ZERO);
            }
            if (totalVolume.signum() == 0) return Optional.empty();

            BigDecimal averagePrice = totalFunds.divide(totalVolume, PRICE_SCALE, RoundingMode.HALF_UP);
            return Optional.of(new TradeResult(averagePrice, totalVolume, tradeUuid, false));
        }
    }

    /**
     * 사용자의 업비트 계좌 정보를 조회한 뒤 지정된 코인(마켓)에 대해 시장가 매수를 수행합니다.
     * 체결이 완료될 때까지 일정 횟수 폴링합니다. 보유 수량 반영은 결제 건 기록과 한 트랜잭션이어야 하므로 호출부가 합니다.
     *
     * <p>주문이 업비트에 접수된 뒤로는 어떤 실패가 나더라도 예외를 던지지 않고
     * {@code isPending=true}로 반환합니다. 예외를 던지면 이미 체결됐거나 체결될 주문의
     * uuid를 잃어버려 사용자의 코인이 유실되기 때문이며, 이후 추적은 매수 폴링 스케줄러가 맡습니다.
     * 주문이 접수됐는지 알 수 없으면 {@link UpbitOrderUnconfirmedException}을 던집니다.
     * 호출부는 같은 identifier로 다시 호출해 이어 가야 하며, 이때 주문이 두 번 접수되지는 않습니다.
     *
     * @param userId 매수를 수행할 사용자 ID
     * @param market 매수할 마켓 (예: KRW-BTC)
     * @param krwAmount 매수할 원화 금액
     * @param identifier 주문 멱등 식별자 (결제 이벤트당 고유)
     * @return 체결 결과 (평단가, 수량, 주문UUID, 지연여부)
     * @throws LinkedAccountNotFoundException 연동된 계좌가 없는 경우
     * @throws UpbitOrderFailedException 업비트가 주문을 거절했고 접수된 주문도 없는 경우
     * @throws UpbitOrderUnconfirmedException 주문이 접수됐는지 알 수 없는 경우
     */
    public TradeResult executeTrade(Long userId, String market, int krwAmount, String identifier) {
        log.info("[UpbitTradeService] 시장가 매수 주문 시작 - userId: {}, market: {}, krwAmount: {}, identifier: {}",
                userId, market, krwAmount, identifier);

        LinkedAccount linkedAccount = linkedAccountRepository.findByUserId(userId)
                .orElseThrow(LinkedAccountNotFoundException::new);

        String accessKey = linkedAccount.getUpbitAccessKey();
        String secretKey = linkedAccount.getUpbitSecretKey();

        // 수수료(0.05%) 역산: 수수료를 포함한 총 출금액이 사용자의 잔돈(krwAmount)을 초과하지 않도록 보정
        int orderAmount = BigDecimal.valueOf(krwAmount)
                .divide(FEE_MULTIPLIER, 0, RoundingMode.FLOOR)
                .intValue();

        String uuid = placeOrderIdempotently(market, orderAmount, accessKey, secretKey, identifier);

        // 이 지점부터 주문은 업비트에 실재한다. uuid를 잃으면 코인이 유실되므로 예외를 밖으로 내보내지 않는다.
        try {
            return awaitExecution(uuid, accessKey, secretKey);
        } catch (CustomException e) {
            log.error("[UpbitTradeService] 주문 접수 후 체결 확인 실패, 비동기 추적으로 전환 - identifier: {}, uuid: {}, 원인: {}",
                    identifier, uuid, e.getMessage());
            return TradeResult.pending(uuid);
        } catch (Exception e) {
            log.error("[UpbitTradeService] 주문 접수 후 예상하지 못한 오류, 비동기 추적으로 전환 - identifier: {}, uuid: {}", identifier, uuid, e);
            return TradeResult.pending(uuid);
        }
    }

    /**
     * identifier를 멱등키로 사용해 시장가 매수 주문을 접수하고 주문 uuid를 반환합니다.
     * 주문 요청이 실패하면 응답만 유실됐거나 동일 identifier 재요청이 거부된 경우일 수 있으므로,
     * identifier로 재조회해 접수된 주문이 있으면 그 주문을 이어 갑니다.
     *
     * <p>실패로 확정하는 것은 업비트가 주문을 거절했고 조회에서도 주문이 없을 때뿐입니다.
     * 응답을 받지 못한 요청은 업비트가 아직 처리하는 중일 수 있어, 바로 뒤의 조회에 주문이 없어도 접수되지 않았다고 볼 수 없습니다.
     */
    private String placeOrderIdempotently(String market, int orderAmount, String accessKey, String secretKey, String identifier) {
        try {
            return upbitOrderClient.placeMarketBuyOrder(market, orderAmount, accessKey, secretKey, identifier).uuid();
        } catch (UpbitOrderFailedException | UpbitOrderUnconfirmedException e) {
            // 키 문제(UpbitInvalidKeyException)는 재조회도 같은 이유로 실패하므로 여기서 잡지 않고 그대로 전파한다
            UpbitOrderResponse existing = findAcceptedOrder(identifier, accessKey, secretKey, e).orElseThrow(() -> e);
            log.warn("[UpbitTradeService] 주문 요청은 실패했으나 identifier로 접수된 주문을 확인, 해당 주문을 이어서 추적 - identifier: {}, uuid: {}",
                    identifier, existing.uuid());
            return existing.uuid();
        }
    }

    private Optional<UpbitOrderResponse> findAcceptedOrder(String identifier, String accessKey, String secretKey, CustomException orderFailure) {
        try {
            return upbitOrderClient.findOrderByIdentifier(identifier, accessKey, secretKey);
        } catch (UpbitOrderInquiryFailedException e) {
            throw new UpbitOrderUnconfirmedException("주문: " + orderFailure.getMessage() + ", 조회: " + e.getMessage());
        }
    }

    /**
     * 접수된 주문의 체결을 최대 {@value #EXECUTION_POLL_ATTEMPTS}회 폴링하며 기다립니다.
     * 시간 내에 체결이 확인되면 체결 결과를, 확인되지 않으면 비동기 추적 대상임을 돌려줍니다.
     */
    private TradeResult awaitExecution(String uuid, String accessKey, String secretKey) {
        for (int i = 0; i < EXECUTION_POLL_ATTEMPTS; i++) {
            sleep();

            UpbitOrderResponse order = upbitOrderClient.getOrderDetails(uuid, accessKey, secretKey);
            if (!order.isClosed()) continue;

            Optional<TradeResult> filled = TradeResult.ofFills(uuid, order.trades());
            if (filled.isPresent()) return filled.get();
        }

        return TradeResult.pending(uuid);
    }

    private void sleep() {
        try {
            Thread.sleep(EXECUTION_POLL_INTERVAL_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
