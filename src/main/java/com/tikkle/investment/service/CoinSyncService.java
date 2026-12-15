package com.tikkle.investment.service;

import com.tikkle.investment.entity.Coin;
import com.tikkle.investment.exception.CoinSyncFailedException;
import com.tikkle.upbit.client.UpbitMarketClient;
import com.tikkle.upbit.dto.response.UpbitMarketResponse;
import com.tikkle.upbit.exception.UpbitMarketInquiryFailedException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 업비트 마켓 목록으로 코인 메타데이터를 동기화한다.
 * 외부 HTTP 호출은 트랜잭션 밖에서 수행하고, DB 반영은 {@link CoinMetadataPersister}의 @Transactional 메서드에 위임한다.
 * (업비트 응답을 기다리는 동안 DB 커넥션을 점유하지 않기 위함.)
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CoinSyncService {
    private final UpbitMarketClient upbitMarketClient;
    private final CoinMetadataPersister coinMetadataPersister;

    /**
     * 업비트 마켓 목록을 조회해 원화 마켓만 코인 메타데이터에 반영합니다.
     * 매수는 원화 입금 뒤 원화 마켓에서만 하므로 BTC·USDT 마켓은 담지 않습니다.
     *
     * @throws UpbitMarketInquiryFailedException 업비트 마켓 목록 조회에 실패한 경우
     * @throws CoinSyncFailedException 반영할 마켓이 없는 경우
     */
    public void sync() {
        log.info("[CoinSyncService] 업비트 마켓 리스트 동기화 시작");
        List<UpbitMarketResponse> markets = upbitMarketClient.getAllMarkets();

        if (markets.isEmpty()) {
            // 빈 응답을 정상으로 취급하면 전체 코인이 비활성화되므로 방어한다
            log.error("[CoinSyncService] 업비트 마켓 리스트가 비어 있어 동기화를 중단합니다");
            throw new CoinSyncFailedException();
        }

        List<UpbitMarketResponse> krwMarkets = markets.stream()
                .filter(market -> market.market().startsWith(Coin.KRW_MARKET_PREFIX))
                .toList();
        if (krwMarkets.isEmpty()) {
            // 원화 마켓이 하나도 없으면 응답 이상으로 보고 기존 코인을 비활성화하지 않는다
            log.error("[CoinSyncService] 업비트 마켓 리스트에 원화 마켓이 없어 동기화를 중단합니다 - 전체 마켓 수: {}", markets.size());
            throw new CoinSyncFailedException();
        }

        coinMetadataPersister.apply(krwMarkets);
    }
}
