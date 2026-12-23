package com.tikkle.investment;

import com.tikkle.investment.entity.Coin;
import com.tikkle.investment.entity.enums.CryptoTheme;
import com.tikkle.investment.exception.CoinNotFoundException;
import com.tikkle.investment.repository.CoinRepository;
import com.tikkle.investment.service.TargetCoinRecommendationService.CoinRecommendation;
import com.tikkle.support.IntegrationTest;
import com.tikkle.support.QueryStatistics;
import com.tikkle.support.UpbitMockServer;
import com.tikkle.user.entity.User;
import jakarta.persistence.EntityManagerFactory;
import okhttp3.mockwebserver.RecordedRequest;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.Arrays;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

/**
 * AI 후보 가운데 상장 중인 코인만 추천하고, 추천할 수 없으면 비트코인으로 대신하는지 확인합니다.
 */
class TargetCoinRecommendationTest extends IntegrationTest {

    @Autowired
    private CoinRepository coinRepository;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    private User owner;

    @BeforeEach
    void setUp() {
        owner = testData.createUser();
        testData.createInvestmentProfile(owner, CryptoTheme.DEFI);
        testData.createCoin("KRW-BTC", "비트코인");
    }

    @Test
    @DisplayName("후보에 상장폐지된 코인이나 없는 코인이 섞여 있으면 빼고 시세를 조회해 고른다")
    void skipsDelistedAndUnknownCandidates() {
        testData.createCoin("KRW-XRP", "엑스알피");
        createDelistedCoin("KRW-ETH", "이더리움");
        // 점수는 AI 순위와 관심 테마(DEFI)로 갈린다. 앞의 둘이 후보로 남으면 엑스알피보다 높은 점수를 받는다
        testData.createCandidateHistory(candidates("KRW-ETH", "KRW-NONE", "KRW-XRP"));
        stubTickers("KRW-XRP");

        CoinRecommendation recommendation = targetCoinRecommendationService.recommendCoin(owner.getId());

        assertSoftly(softly -> {
            softly.assertThat(recommendation.market()).as("추천 코인").isEqualTo("KRW-XRP");
            softly.assertThat(recommendation.coinName()).as("코인 이름").isEqualTo("이름-KRW-XRP");
            softly.assertThat(recommendation.coin().getMarket()).as("결제 건에 연결할 코인").isEqualTo("KRW-XRP");
        });
        assertThat(UpbitMockServer.receivedRequests()).extracting(RecordedRequest::getPath)
                .containsExactly("/v1/ticker?markets=KRW-XRP");
    }

    @Test
    @DisplayName("후보가 모두 상장폐지됐으면 시세를 조회하지 않고 비트코인을 추천한다")
    void fallsBackToBitcoinWhenEveryCandidateIsDelisted() {
        createDelistedCoin("KRW-ETH", "이더리움");
        testData.createCandidateHistory(candidates("KRW-ETH"));

        CoinRecommendation recommendation = targetCoinRecommendationService.recommendCoin(owner.getId());

        assertBitcoin(recommendation);
        assertThat(UpbitMockServer.receivedRequests()).isEmpty();
    }

    @Test
    @DisplayName("시세 조회에 실패하면 비트코인을 추천한다")
    void fallsBackToBitcoinWhenTickerInquiryFails() {
        testData.createCoin("KRW-XRP", "엑스알피");
        testData.createCandidateHistory(candidates("KRW-XRP"));
        UpbitMockServer.enqueueJson(500, "{}");

        assertBitcoin(targetCoinRecommendationService.recommendCoin(owner.getId()));
    }

    @Test
    @DisplayName("비트코인으로 대신해야 하는데 비트코인이 비활성이면 추천하지 않는다")
    void failsWhenBitcoinIsInactive() {
        Coin bitcoin = coinRepository.findById("KRW-BTC").orElseThrow();
        bitcoin.deactivate();
        coinRepository.save(bitcoin);

        assertThatThrownBy(() -> targetCoinRecommendationService.recommendCoin(owner.getId()))
                .isInstanceOf(CoinNotFoundException.class);
    }

    @Test
    @DisplayName("상장된 코인이 많아도 후보 코인만 한 번 조회한다")
    void readsOnlyCandidateCoins() throws Exception {
        String[] markets = IntStream.rangeClosed(1, 40).mapToObj(number -> "KRW-C" + number).toArray(String[]::new);
        for (String market : markets) {
            testData.createCoin(market, market);
        }
        String[] candidateMarkets = Arrays.copyOf(markets, 15);
        testData.createCandidateHistory(candidates(candidateMarkets));
        stubTickers(candidateMarkets);
        // 첫 추천이 후보 목록을 Redis 에 올려 두므로, 평소 결제와 같은 두 번째 추천을 센다
        targetCoinRecommendationService.recommendCoin(owner.getId());

        Statistics statistics = QueryStatistics.of(entityManagerFactory, () -> targetCoinRecommendationService.recommendCoin(owner.getId()));

        assertSoftly(softly -> {
            softly.assertThat(statistics.getEntityStatistics(Coin.class.getName()).getLoadCount()).as("읽은 코인 행 수").isEqualTo(15);
            softly.assertThat(statistics.getPrepareStatementCount()).as("SQL 수(투자 성향 1 + 후보 코인 1 + 최근 매수 1)").isEqualTo(3);
        });
    }

    private void assertBitcoin(CoinRecommendation recommendation) {
        assertSoftly(softly -> {
            softly.assertThat(recommendation.market()).as("추천 코인").isEqualTo("KRW-BTC");
            softly.assertThat(recommendation.coinName()).as("코인 이름").isEqualTo("비트코인");
            softly.assertThat(recommendation.coin().getMarket()).as("결제 건에 연결할 코인").isEqualTo("KRW-BTC");
        });
    }

    private void createDelistedCoin(String market, String koreanName) {
        Coin coin = testData.createCoin(market, koreanName);
        coin.deactivate();
        coinRepository.save(coin);
    }

    /**
     * 관심 테마가 모두 같은 후보 목록을 AI 순위대로 만듭니다.
     */
    private static String candidates(String... markets) {
        return Arrays.stream(markets)
                .map(market -> """
                        {"market":"%s","coinName":"이름-%s","reason":"테스트","theme":"DEFI","isMeme":false}"""
                        .formatted(market, market))
                .collect(Collectors.joining(",", "{\"candidates\":[", "]}"));
    }

    private static void stubTickers(String... markets) {
        String body = Arrays.stream(markets)
                .map(market -> """
                        {"market":"%s","trade_price":1000,"signed_change_rate":0.01,"acc_trade_price_24h":1000000000}"""
                        .formatted(market))
                .collect(Collectors.joining(",", "[", "]"));
        UpbitMockServer.stubJson("GET", "/v1/ticker?markets=" + String.join(",", markets), 200, body);
    }
}
