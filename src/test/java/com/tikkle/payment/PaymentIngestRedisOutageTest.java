package com.tikkle.payment;

import com.tikkle.investment.entity.enums.CryptoTheme;
import com.tikkle.investment.exception.CoinNotFoundException;
import com.tikkle.payment.entity.PaymentEvent;
import com.tikkle.payment.entity.enums.PaymentCategory;
import com.tikkle.payment.entity.enums.PaymentStatus;
import com.tikkle.payment.entity.enums.RuleType;
import com.tikkle.payment.repository.PaymentEventRepository;
import com.tikkle.support.IntegrationTest;
import com.tikkle.support.PaymentIngestRequests;
import com.tikkle.support.UpbitMockServer;
import com.tikkle.user.entity.User;
import com.tikkle.user.entity.enums.TwoFactorProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.web.MockHttpServletResponse;
import org.testcontainers.containers.GenericContainer;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.Mockito.doAnswer;

/**
 * Redis 가 응답하지 않는 동안에도 결제 수신 API(POST /api/payments)가 결제를 처리하는지 확인합니다.
 * Redis 컨테이너를 일시 정지해 연결은 살아 있고 응답만 없는 상태를 만듭니다. 모든 테스트가 같은 컨테이너를 쓰므로 끝나면 반드시 다시 돌립니다.
 */
@ExtendWith(OutputCaptureExtension.class)
class PaymentIngestRedisOutageTest extends IntegrationTest {

    private static final String TRANSACTION_ID = "tx-redis-outage-test";
    private static final String MERCHANT = "스타벅스 강남점";
    private static final String BITCOIN_MARKET = "KRW-BTC";
    private static final String ETHEREUM_MARKET = "KRW-ETH";
    private static final String KEY_SKIPPED_LOG = "[PaymentService] 멱등 키를 확인하지 못해";

    // 10,000원 단위 올림 규칙에서 잔돈 5,500원(매수 대상)이 된다
    private static final int AMOUNT_TO_INVEST = 4_500;

    // 앱이 결제 수신 응답을 기다리는 시간. 이보다 늦으면 앱은 연결을 끊고 다시 보내지 않는다
    private static final Duration APP_READ_TIMEOUT = Duration.ofSeconds(10);

    private static final String CANDIDATES = """
            {"candidates":[
              {"market":"KRW-ETH","coinName":"이더리움","reason":"테스트","theme":"DEFI","isMeme":false},
              {"market":"KRW-BTC","coinName":"비트코인","reason":"테스트","theme":"LAYER_1","isMeme":false}
            ]}""";
    private static final String TICKERS = """
            [{"market":"KRW-ETH","trade_price":4000000,"signed_change_rate":0.01,"acc_trade_price_24h":1000000000},
             {"market":"KRW-BTC","trade_price":90000000,"signed_change_rate":0.01,"acc_trade_price_24h":1000000000}]""";

    @Autowired
    private PaymentEventRepository paymentEventRepository;

    @Autowired
    private PaymentIngestRequests ingestRequests;

    @Autowired
    @Qualifier("redisContainer")
    private GenericContainer<?> redisContainer;

    private User owner;
    private boolean paused;

    @BeforeEach
    void setUp() {
        owner = testData.createUser();
        testData.createLinkedAccount(owner, TwoFactorProvider.KAKAO);
        testData.createSpareChangeRule(owner, PaymentCategory.CAFE, RuleType.ROUND_UP_10000);
        testData.createCategoryMapping("스타벅스", PaymentCategory.CAFE);
        testData.createCoin(BITCOIN_MARKET, "비트코인");
        testData.createCoin(ETHEREUM_MARKET, "이더리움");
        testData.createInvestmentProfile(owner, CryptoTheme.DEFI);
        testData.createCandidateHistory(CANDIDATES);
        UpbitMockServer.stubJson("GET", "/v1/ticker?markets=KRW-ETH,KRW-BTC", 200, TICKERS);
    }

    @AfterEach
    void resumeRedis() {
        if (paused) {
            redisContainer.getDockerClient().unpauseContainerCmd(redisContainer.getContainerId()).exec();
            paused = false;
        }
    }

    @Test
    @DisplayName("Redis 가 응답하지 않아도 설정과 추천 후보를 DB 에서 읽어, 앱이 기다리는 시간 안에 결제를 승인 대기로 저장한다")
    void savesPaymentWhileRedisDoesNotRespond(CapturedOutput output) throws Exception {
        pauseRedis();

        long startedAt = System.nanoTime();
        MockHttpServletResponse response = send();
        Duration elapsed = Duration.ofNanos(System.nanoTime() - startedAt);

        assertSoftly(softly -> {
            softly.assertThat(response.getStatus()).as("응답 코드").isEqualTo(200);
            // 후보군을 DB 이력에서 읽었으면 1순위 이더리움이, 읽지 못했으면 기본값 비트코인이 나온다
            softly.assertThat(bodyOf(response)).as("응답 본문")
                    .contains("\"actionType\":\"PENDING_PURCHASE\"", "\"market\":\"" + ETHEREUM_MARKET + "\"");
            softly.assertThat(elapsed).as("걸린 시간").isLessThan(APP_READ_TIMEOUT);
            softly.assertThat(savedEvents()).as("원장").extracting(PaymentEvent::getStatus)
                    .containsExactly(PaymentStatus.PENDING_PURCHASE);
            softly.assertThat(Pattern.compile(KEY_SKIPPED_LOG, Pattern.LITERAL).matcher(output.getOut()).results().count())
                    .as("멱등 키를 건너뛴 오류 로그 수").isEqualTo(1);
        });
    }

    @Test
    @DisplayName("Redis 가 응답하지 않는 동안 같은 거래가 다시 와도 중복(PAYMENT-009)으로 거절하고 원장은 한 건이다")
    void rejectsDuplicateByLedgerWhileRedisDoesNotRespond() throws Exception {
        pauseRedis();

        MockHttpServletResponse first = send();
        MockHttpServletResponse second = send();

        assertSoftly(softly -> {
            softly.assertThat(first.getStatus()).as("첫 응답 코드").isEqualTo(200);
            softly.assertThat(second.getStatus()).as("두 번째 응답 코드").isEqualTo(409);
            softly.assertThat(bodyOf(second)).as("두 번째 응답 본문").contains("PAYMENT-009");
            softly.assertThat(savedEvents()).as("원장").hasSize(1);
        });
    }

    @Test
    @DisplayName("처리에 실패한 뒤 Redis 가 응답하지 않아 멱등 키를 지우지 못해도 원래 오류를 돌려준다")
    void returnsOriginalErrorWhenKeyCannotBeDeleted() throws Exception {
        // 멱등 키를 잡고 설정을 읽은 뒤에 Redis 가 멈추고, 이어서 코인 추천이 실패하는 상황
        doAnswer(invocation -> {
            pauseRedis();
            throw new CoinNotFoundException();
        }).when(targetCoinRecommendationService).recommendCoin(owner.getId());

        MockHttpServletResponse response = send();

        assertSoftly(softly -> {
            softly.assertThat(response.getStatus()).as("응답 코드").isEqualTo(404);
            softly.assertThat(bodyOf(response)).as("응답 본문").contains("INVESTMENT-003");
            softly.assertThat(savedEvents()).as("원장").isEmpty();
        });
    }

    private void pauseRedis() {
        redisContainer.getDockerClient().pauseContainerCmd(redisContainer.getContainerId()).exec();
        paused = true;
    }

    private MockHttpServletResponse send() throws Exception {
        String body = ingestRequests.body(owner.getId(), "KBANK", "1234", MERCHANT, AMOUNT_TO_INVEST, TRANSACTION_ID);
        return mockMvc.perform(ingestRequests.signed(body)).andReturn().getResponse();
    }

    private String bodyOf(MockHttpServletResponse response) {
        return new String(response.getContentAsByteArray(), StandardCharsets.UTF_8);
    }

    private List<PaymentEvent> savedEvents() {
        return paymentEventRepository.findAll();
    }
}
