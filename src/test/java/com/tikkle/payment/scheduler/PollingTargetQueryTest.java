package com.tikkle.payment.scheduler;

import com.tikkle.investment.entity.Coin;
import com.tikkle.payment.entity.PaymentEvent;
import com.tikkle.payment.entity.enums.PaymentStatus;
import com.tikkle.payment.repository.PaymentEventRepository;
import com.tikkle.payment.repository.PollingTarget;
import com.tikkle.support.IntegrationTest;
import com.tikkle.support.TestDataFactory;
import com.tikkle.support.UpbitMockServer;
import com.tikkle.user.entity.LinkedAccount;
import com.tikkle.user.entity.User;
import com.tikkle.user.entity.enums.TwoFactorProvider;
import jakarta.persistence.EntityManagerFactory;
import okhttp3.mockwebserver.RecordedRequest;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 폴러가 대기 중인 결제 건을 어떻게 읽는지 확인합니다.
 */
class PollingTargetQueryTest extends IntegrationTest {

    private static final Duration BEFORE_TIMEOUT = Duration.ofSeconds(60);

    @Autowired
    private UpbitDepositPollingProcessor depositPollingProcessor;

    @Autowired
    private UpbitTradePollingProcessor tradePollingProcessor;

    @Autowired
    private PaymentEventRepository paymentEventRepository;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private Coin coin;

    @BeforeEach
    void setUp() {
        coin = testData.createCoin("KRW-BTC", "비트코인");
    }

    @ParameterizedTest(name = "대기 {0}건")
    @DisplayName("대기 건이 늘어도 한 주기에 SQL을 한 번만 보낸다")
    @ValueSource(ints = {1, 10})
    void readsAllWaitingEventsWithOneQuery(int count) {
        for (int i = 0; i < count; i++) {
            User user = linkedUser();
            pendingDeposit(user, "deposit-" + i);
            testData.createPendingTradeEvent(user.getId(), coin, "order-" + i, BEFORE_TIMEOUT);
            UpbitMockServer.stubJson("GET", "/v1/order?uuid=order-" + i, 200, """
                    {"uuid": "order-%d", "state": "wait", "market": "KRW-BTC", "trades": []}
                    """.formatted(i));
        }

        assertThat(sqlCountOf(this::pollDeposits)).as("입금 폴러").isEqualTo(1);
        assertThat(sqlCountOf(this::pollTrades)).as("체결 폴러").isEqualTo(1);
        assertThat(UpbitMockServer.receivedRequests()).hasSize(count * 2);
    }

    @Test
    @DisplayName("연동 계좌나 매수할 코인이 없는 건도 대기 목록에서 빠지지 않는다")
    void keepsEventsWithoutAccountOrCoin() {
        PaymentEvent complete = pendingDeposit(linkedUser(), "deposit-1");
        PaymentEvent withoutAccount = pendingDeposit(testData.createUser(), "deposit-2");
        PaymentEvent withoutCoin = testData.createPendingDepositEvent(linkedUser().getId(), null, "deposit-3", BEFORE_TIMEOUT);

        List<PollingTarget> targets = paymentEventRepository.findPollingTargets(PaymentStatus.PENDING_DEPOSIT);

        assertThat(targets).extracting(PollingTarget::eventId)
                .containsExactly(complete.getId(), withoutAccount.getId(), withoutCoin.getId());
        assertThat(targets).extracting(PollingTarget::hasUpbitKey).containsExactly(true, false, true);
        assertThat(targets).extracting(PollingTarget::market).containsExactly("KRW-BTC", "KRW-BTC", null);
        assertThat(targets).extracting(PollingTarget::coinName).containsExactly("비트코인", "비트코인", null);
    }

    @Test
    @DisplayName("업비트에는 복호화한 키로 요청하고, 읽어 둔 결제 건을 로그에 찍어도 키는 나오지 않는다")
    void usesDecryptedKeyWithoutExposingIt() {
        pendingDeposit(linkedUser(), "deposit-1");

        pollDeposits();

        RecordedRequest request = UpbitMockServer.receivedRequests().get(0);
        String tokenPayload = request.getHeader(HttpHeaders.AUTHORIZATION).split("\\.")[1];
        assertThat(new String(Base64.getUrlDecoder().decode(tokenPayload), StandardCharsets.UTF_8))
                .contains(TestDataFactory.UPBIT_ACCESS_KEY);

        PollingTarget target = paymentEventRepository.findPollingTargets(PaymentStatus.PENDING_DEPOSIT).get(0);
        assertThat(target.toString())
                .doesNotContain(TestDataFactory.UPBIT_ACCESS_KEY, TestDataFactory.UPBIT_SECRET_KEY)
                .doesNotContain(target.encryptedAccessKey(), target.encryptedSecretKey());
    }

    @Test
    @DisplayName("한 사용자의 업비트 키를 복호화할 수 없어도 다른 사용자의 건은 그대로 처리한다")
    void processesOthersWhenOneKeyCannotBeDecrypted() {
        User broken = testData.createUser();
        LinkedAccount brokenAccount = testData.createLinkedAccount(broken, TwoFactorProvider.KAKAO);
        jdbcTemplate.update("UPDATE linked_accounts SET upbit_access_key = 'AAAA' WHERE id = ?", brokenAccount.getId());
        pendingDeposit(broken, "deposit-1");
        pendingDeposit(linkedUser(), "deposit-2");

        pollDeposits();

        assertThat(UpbitMockServer.receivedRequests()).extracting(RecordedRequest::getPath)
                .containsExactly("/v1/deposit?uuid=deposit-2");
    }

    private User linkedUser() {
        User user = testData.createUser();
        testData.createLinkedAccount(user, TwoFactorProvider.KAKAO);
        return user;
    }

    /**
     * 2차 인증을 기다리는 건을 만들고, 업비트도 아직 대기 중이라고 답하게 합니다.
     */
    private PaymentEvent pendingDeposit(User user, String depositUuid) {
        UpbitMockServer.stubJson("GET", "/v1/deposit?uuid=" + depositUuid, 200, """
                {"type": "deposit", "uuid": "%s", "currency": "KRW", "state": "PROCESSING", "amount": "5500"}
                """.formatted(depositUuid));
        return testData.createPendingDepositEvent(user.getId(), coin, depositUuid, BEFORE_TIMEOUT);
    }

    private void pollDeposits() {
        new UpbitDepositPollingScheduler(paymentEventRepository, depositPollingProcessor, pollerHeartbeat).pollDepositStatus();
    }

    private void pollTrades() {
        new UpbitTradePollingScheduler(paymentEventRepository, tradePollingProcessor, pollerHeartbeat).pollTradeStatus();
    }

    private long sqlCountOf(Runnable work) {
        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.setStatisticsEnabled(true);
        statistics.clear();
        try {
            work.run();
            return statistics.getPrepareStatementCount();
        } finally {
            statistics.setStatisticsEnabled(false);
        }
    }
}
