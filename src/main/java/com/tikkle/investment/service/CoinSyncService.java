package com.tikkle.investment.service;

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
     * 업비트 마켓 목록을 조회해 코인 메타데이터에 반영합니다.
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

        coinMetadataPersister.apply(markets);
    }
}
