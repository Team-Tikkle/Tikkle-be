package com.tikkle.investment.service;

import com.tikkle.investment.entity.Coin;
import com.tikkle.investment.repository.CoinRepository;
import com.tikkle.upbit.dto.response.UpbitMarketResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 업비트 마켓 목록을 코인 메타데이터 표에 트랜잭션 안에서 반영한다.
 * 네트워크 I/O와 분리하기 위해 {@link CoinSyncService}에서 별도 빈으로 호출된다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CoinMetadataPersister {
    private final CoinRepository coinRepository;

    /**
     * 신규 코인을 추가하고, 이름이 바뀐 코인을 갱신하고, 재상장 코인을 활성화합니다.
     * 업비트 목록에서 사라진 코인(상장폐지)은 비활성화하여 시세 조회 대상에서 제외합니다.
     *
     * @param markets 업비트에서 조회한 마켓 목록 (비어 있지 않아야 한다)
     */
    @Transactional
    public void apply(List<UpbitMarketResponse> markets) {
        Map<String, Coin> existingCoins = coinRepository.findAll().stream()
                .collect(Collectors.toMap(Coin::getMarket, c -> c));

        int insertCount = 0;
        int updateCount = 0;
        int reactivateCount = 0;

        for (UpbitMarketResponse marketResponse : markets) {
            Coin existing = existingCoins.get(marketResponse.market());

            if (existing != null) {
                if (!existing.getKoreanName().equals(marketResponse.koreanName()) ||
                    !existing.getEnglishName().equals(marketResponse.englishName())) {
                    existing.updateNames(marketResponse.koreanName(), marketResponse.englishName());
                    updateCount++;
                }
                if (!existing.isActive()) { // 재상장
                    existing.activate();
                    reactivateCount++;
                }
            } else {
                Coin newCoin = Coin.builder()
                        .market(marketResponse.market())
                        .koreanName(marketResponse.koreanName())
                        .englishName(marketResponse.englishName())
                        .build();
                coinRepository.save(newCoin);
                insertCount++;
            }
        }

        // 업비트 응답에 없는 코인은 상장폐지로 간주하고 비활성화 (원장 FK 보존을 위해 삭제하지 않음)
        Set<String> liveMarkets = markets.stream()
                .map(UpbitMarketResponse::market)
                .collect(Collectors.toSet());

        List<String> delistedMarkets = existingCoins.values().stream()
                .filter(Coin::isActive)
                .filter(coin -> !liveMarkets.contains(coin.getMarket()))
                .peek(Coin::deactivate)
                .map(Coin::getMarket)
                .toList();

        if (!delistedMarkets.isEmpty()) {
            log.warn("[CoinMetadataPersister] 상장폐지 코인 비활성화 처리 - markets: {}", delistedMarkets);
        }

        log.info("[CoinMetadataPersister] 업비트 마켓 리스트 동기화 완료 - 신규: {}, 업데이트: {}, 재상장: {}, 상장폐지: {}",
                insertCount, updateCount, reactivateCount, delistedMarkets.size());
    }
}
