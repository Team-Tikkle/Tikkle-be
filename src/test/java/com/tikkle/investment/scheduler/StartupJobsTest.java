package com.tikkle.investment.scheduler;

import com.tikkle.insight.scheduler.MarketTopicScheduler;
import com.tikkle.investment.entity.AiRecommendationHistory;
import com.tikkle.investment.entity.Coin;
import com.tikkle.investment.entity.enums.RiskTolerance;
import com.tikkle.investment.entity.enums.TrendSensitivity;
import com.tikkle.investment.repository.AiRecommendationHistoryRepository;
import com.tikkle.investment.repository.CoinRepository;
import com.tikkle.investment.service.AiPortfolioService;
import com.tikkle.notification.service.PushNotificationService;
import com.tikkle.payment.scheduler.PendingOrderExpirationScheduler;
import com.tikkle.payment.scheduler.PollerHeartbeat;
import com.tikkle.payment.scheduler.UpbitDepositPollingScheduler;
import com.tikkle.payment.scheduler.UpbitTradePollingScheduler;
import com.tikkle.support.DatabaseCleaner;
import com.tikkle.support.TestcontainersConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import jakarta.persistence.EntityManagerFactory;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * 서버가 뜰 때 실행되는 작업(코인 메타데이터 동기화, AI 후보 생성)을 검증합니다.
 *
 * <p>공통 부모({@code IntegrationTest})는 기동 작업을 모두 가짜로 바꾸므로, 이 클래스는 코인 동기화 스케줄러를
 * 진짜로 둔 컨텍스트를 따로 띄웁니다. 업비트는 이 클래스 전용 대역 서버가 대신합니다. 공용 대역 서버를 쓰면
 * 기동 중 보낸 요청이 "기동 중 업비트를 호출하지 않는다"를 확인하는 테스트에 섞이기 때문입니다.</p>
 *
 * <p>전용 대역 서버는 준비한 응답이 없으면 500 을 돌려줍니다. 그래서 이 컨텍스트는 업비트 마켓 조회가 실패하는
 * 상태로 기동합니다.</p>
 */
@SpringBootTest
@ActiveProfiles("test")
@Import({TestcontainersConfig.class, DatabaseCleaner.class})
class StartupJobsTest {

    private static final String MARKET_ALL_PATH = "/v1/market/all?isDetails=false";
    private static final StartupUpbitServer UPBIT = new StartupUpbitServer();

    @MockitoBean
    UpbitDepositPollingScheduler upbitDepositPollingScheduler;

    @MockitoBean
    UpbitTradePollingScheduler upbitTradePollingScheduler;

    @MockitoBean
    PollerHeartbeat pollerHeartbeat;

    @MockitoBean
    PendingOrderExpirationScheduler pendingOrderExpirationScheduler;

    @MockitoBean
    AiPortfolioScheduler aiPortfolioScheduler;

    @MockitoBean
    MarketTopicScheduler marketTopicScheduler;

    @MockitoBean(name = "googleGenAiChatModel")
    ChatModel googleGenAiChatModel;

    @MockitoBean(name = "openAiChatModel")
    ChatModel openAiChatModel;

    @MockitoBean
    PushNotificationService pushNotificationService;

    @MockitoSpyBean
    AiPortfolioService aiPortfolioService;

    @Autowired
    CoinSyncScheduler coinSyncScheduler;

    @Autowired
    CoinRepository coinRepository;

    @Autowired
    AiRecommendationHistoryRepository historyRepository;

    @Autowired
    ApplicationAvailability applicationAvailability;

    @Autowired
    DataSource dataSource;

    @Autowired
    EntityManagerFactory entityManagerFactory;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Autowired
    DatabaseCleaner databaseCleaner;

    @DynamicPropertySource
    static void upbitProperties(DynamicPropertyRegistry registry) {
        registry.add("upbit.api.base-url", UPBIT::baseUrl);
    }

    @BeforeEach
    void resetState() {
        databaseCleaner.clean();
        UPBIT.clearResponses();
    }

    @Test
    @DisplayName("기동할 때 업비트 마켓 조회가 실패해도 서버는 뜨고 요청을 받을 준비가 된다")
    void startsWhenUpbitMarketListFailsOnStartup() {
        assertThat(UPBIT.firstRequestPath()).isEqualTo(MARKET_ALL_PATH);
        assertThat(applicationAvailability.getReadinessState()).isEqualTo(ReadinessState.ACCEPTING_TRAFFIC);
    }

    @Test
    @DisplayName("업비트 마켓 조회가 실패하면 예외를 밖으로 던지지 않고 코인 표를 그대로 둔다")
    void keepsCoinsWhenUpbitMarketListFails() {
        saveCoin("KRW-BTC");

        assertThatCode(() -> coinSyncScheduler.syncCoinMetadata()).doesNotThrowAnyException();

        assertThat(coinRepository.findAllByIsActiveTrue()).extracting(Coin::getMarket).containsExactly("KRW-BTC");
    }

    @Test
    @DisplayName("업비트가 빈 목록을 주면 아무것도 바꾸지 않고 예외도 밖으로 던지지 않는다")
    void keepsCoinsWhenUpbitReturnsEmptyList() {
        saveCoin("KRW-BTC");
        UPBIT.enqueue(200, "[]", Duration.ZERO);

        assertThatCode(() -> coinSyncScheduler.syncCoinMetadata()).doesNotThrowAnyException();

        assertThat(coinRepository.findAllByIsActiveTrue()).extracting(Coin::getMarket).containsExactly("KRW-BTC");
    }

    @Test
    @DisplayName("업비트 응답을 기다리는 동안에는 DB 커넥션을 쥐지 않는다")
    void holdsNoConnectionWhileWaitingForUpbit() throws Exception {
        UPBIT.enqueue(200, marketsJson(List.of("KRW-BTC")), Duration.ofSeconds(2));
        HikariPoolMXBean pool = dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean();

        CompletableFuture<Void> sync = CompletableFuture.runAsync(() -> coinSyncScheduler.syncCoinMetadata());
        // 응답은 2초 뒤에 온다. 그 전 구간(0.2~1.5초)에서 활성 커넥션 수의 최댓값을 잰다
        Thread.sleep(200);
        int maxActive = 0;
        long until = System.nanoTime() + Duration.ofMillis(1300).toNanos();
        while (System.nanoTime() < until) {
            maxActive = Math.max(maxActive, pool.getActiveConnections());
            Thread.sleep(20);
        }
        sync.get(10, TimeUnit.SECONDS);

        assertThat(maxActive).as("업비트 응답을 기다리는 동안 쥔 DB 커넥션 수").isZero();
        assertThat(coinRepository.findAllByIsActiveTrue()).extracting(Coin::getMarket).containsExactly("KRW-BTC");
    }

    @Test
    @DisplayName("빈 코인 표의 첫 동기화는 원화 마켓만 저장하고, 새 코인마다 조회 없이 INSERT 만 한다")
    void firstSyncStoresOnlyKrwMarketsWithoutExtraSelects() {
        // 2026-12-15 업비트 공개 마켓 목록의 구성: 원화 306, BTC 351, USDT 271
        List<String> markets = new ArrayList<>();
        markets.addAll(markets("KRW", 306));
        markets.addAll(markets("BTC", 351));
        markets.addAll(markets("USDT", 271));
        UPBIT.enqueue(200, marketsJson(markets), Duration.ZERO);

        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.clear();
        statistics.setStatisticsEnabled(true);
        try {
            coinSyncScheduler.syncCoinMetadata();
        } finally {
            statistics.setStatisticsEnabled(false);
        }
        long statementCount = statistics.getPrepareStatementCount();

        long rowCount = coinRepository.count();
        List<Coin> activeCoins = coinRepository.findAllByIsActiveTrue();
        assertSoftly(softly -> {
            softly.assertThat(statementCount).as("첫 동기화에서 실행한 SQL 문 수 (전체 조회 1 + INSERT 306)").isEqualTo(1 + 306);
            softly.assertThat(rowCount).as("저장된 코인 행 수").isEqualTo(306);
            softly.assertThat(activeCoins).as("활성 코인").allMatch(coin -> coin.getMarket().startsWith("KRW-"));
        });
    }

    @Test
    @DisplayName("이미 있는 원화 외 코인은 지우지 않고 비활성화한다")
    void deactivatesNonKrwCoinsWithoutDeleting() {
        saveCoin("KRW-BTC");
        saveCoin("BTC-ETH");
        saveCoin("USDT-XRP");
        UPBIT.enqueue(200, marketsJson(List.of("KRW-BTC", "KRW-ETH", "BTC-ETH", "USDT-XRP")), Duration.ZERO);

        coinSyncScheduler.syncCoinMetadata();

        assertThat(coinRepository.findAllByIsActiveTrue()).extracting(Coin::getMarket)
                .containsExactlyInAnyOrder("KRW-BTC", "KRW-ETH");
        assertThat(coinRepository.count()).as("지운 행 없이 남은 행 수").isEqualTo(4);
    }

    @Test
    @DisplayName("업비트 목록에 원화 마켓이 하나도 없으면 아무것도 바꾸지 않는다")
    void keepsCoinsWhenNoKrwMarketInList() {
        saveCoin("KRW-BTC");
        UPBIT.enqueue(200, marketsJson(List.of("BTC-ETH", "USDT-XRP")), Duration.ZERO);

        assertThatCode(() -> coinSyncScheduler.syncCoinMetadata()).doesNotThrowAnyException();

        assertThat(coinRepository.findAll()).extracting(Coin::getMarket).containsExactly("KRW-BTC");
        assertThat(coinRepository.findAllByIsActiveTrue()).extracting(Coin::getMarket).containsExactly("KRW-BTC");
    }

    @Test
    @DisplayName("성향 조합 9개가 모두 12시간 안에 만들어졌으면 기동할 때 AI 후보를 다시 만들지 않는다")
    void skipsStartupGenerationWhenAllCombosAreFresh() {
        doNothing().when(aiPortfolioService).generateMacroUniverses();
        saveHistoryForAllCombos(Duration.ofHours(1));

        new AiPortfolioScheduler(aiPortfolioService).onApplicationReady();

        verify(aiPortfolioService, never()).generateMacroUniverses();
    }

    @Test
    @DisplayName("한 조합이라도 12시간보다 오래됐으면 기동할 때 AI 후보를 다시 만든다")
    void generatesOnStartupWhenAnyComboIsStale() {
        doNothing().when(aiPortfolioService).generateMacroUniverses();
        saveHistoryForAllCombos(Duration.ofHours(1));
        setHistoryAge(RiskTolerance.HOLD.name() + ":" + TrendSensitivity.PARTIAL_TREND.name(), Duration.ofHours(13));

        new AiPortfolioScheduler(aiPortfolioService).onApplicationReady();

        verify(aiPortfolioService, times(1)).generateMacroUniverses();
    }

    @Test
    @DisplayName("이력이 없으면 기동할 때 AI 후보를 만든다")
    void generatesOnStartupWhenNoHistory() {
        doNothing().when(aiPortfolioService).generateMacroUniverses();

        new AiPortfolioScheduler(aiPortfolioService).onApplicationReady();

        verify(aiPortfolioService, times(1)).generateMacroUniverses();
    }

    private void saveCoin(String market) {
        coinRepository.save(Coin.builder().market(market).koreanName(market).englishName(market).build());
    }

    private void saveHistoryForAllCombos(Duration age) {
        for (RiskTolerance risk : RiskTolerance.values()) {
            for (TrendSensitivity trend : TrendSensitivity.values()) {
                String hashKey = risk.name() + ":" + trend.name();
                historyRepository.save(AiRecommendationHistory.builder()
                        .profileHashKey(hashKey)
                        .fngIndex("50")
                        .btcDominance("55")
                        .weeklyTrend("보합")
                        .candidatesJson("{\"candidates\":[]}")
                        .build());
                setHistoryAge(hashKey, age);
            }
        }
    }

    private void setHistoryAge(String hashKey, Duration age) {
        jdbcTemplate.update("UPDATE ai_recommendation_history SET created_at = ? WHERE profile_hash_key = ?",
                Timestamp.valueOf(LocalDateTime.now().minus(age)), hashKey);
    }

    private static List<String> markets(String quote, int count) {
        List<String> markets = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            markets.add(quote + "-C" + i);
        }
        return markets;
    }

    private static String marketsJson(List<String> markets) {
        return markets.stream()
                .map(market -> "{\"market\":\"" + market + "\",\"korean_name\":\"" + market
                        + "\",\"english_name\":\"" + market + "\"}")
                .collect(Collectors.joining(",", "[", "]"));
    }

    /**
     * 이 클래스 전용 업비트 대역 서버입니다. 넣어 둔 응답을 순서대로 돌려주고, 없으면 500 을 돌려줍니다.
     */
    private static final class StartupUpbitServer {

        private final MockWebServer server = new MockWebServer();
        private final Queue<MockResponse> responses = new ConcurrentLinkedQueue<>();
        private final AtomicReference<String> firstRequestPath = new AtomicReference<>();

        private StartupUpbitServer() {
            server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    firstRequestPath.compareAndSet(null, request.getPath());
                    MockResponse next = responses.poll();
                    return next != null ? next : json(500, "{\"error\":{\"name\":\"server_error\"}}");
                }
            });
            try {
                server.start();
            } catch (IOException e) {
                throw new UncheckedIOException("업비트 대역 서버를 시작하지 못했습니다.", e);
            }
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    server.shutdown();
                } catch (IOException ignored) {
                    // JVM 종료 중이라 무시한다
                }
            }));
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getPort();
        }

        String firstRequestPath() {
            return firstRequestPath.get();
        }

        void enqueue(int status, String body, Duration headersDelay) {
            responses.add(json(status, body).setHeadersDelay(headersDelay.toMillis(), TimeUnit.MILLISECONDS));
        }

        void clearResponses() {
            responses.clear();
        }

        private static MockResponse json(int status, String body) {
            return new MockResponse()
                    .setResponseCode(status)
                    .setHeader("Content-Type", "application/json")
                    .setBody(body);
        }
    }
}
