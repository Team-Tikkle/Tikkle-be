package com.tikkle.payment.scheduler;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.tikkle.investment.entity.Coin;
import com.tikkle.payment.entity.PaymentEvent;
import com.tikkle.payment.entity.enums.PaymentStatus;
import com.tikkle.payment.repository.PaymentEventRepository;
import com.tikkle.support.IntegrationTest;
import com.tikkle.support.UpbitMockServer;
import com.tikkle.user.entity.User;
import com.tikkle.user.entity.enums.TwoFactorProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.util.List;

import static com.tikkle.support.LogRecorder.atLevel;
import static com.tikkle.support.LogRecorder.logsDuring;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 폴러가 기다리는 동안에는 조용하고, 업비트가 답하지 않으면 한 줄로 원인을 남기는지 확인합니다.
 * 운영 오류 알람은 ERROR 줄 수를 세므로, 같은 실패를 여러 줄로 적으면 알람이 실제보다 빨리 울립니다.
 */
class PollingLogTest extends IntegrationTest {

    private static final Duration JUST_REQUESTED = Duration.ofSeconds(30);
    private static final String DEPOSIT_PATH = "/v1/deposit?uuid=deposit-uuid-1";
    private static final String ORDER_PATH = "/v1/order?uuid=order-uuid-1";
    private static final String SERVER_ERROR = "{\"error\":{\"name\":\"server_error\",\"message\":\"잠시 후 다시 시도\"}}";

    @Autowired
    private PaymentEventRepository paymentEventRepository;

    @Autowired
    private UpbitDepositPollingProcessor depositPollingProcessor;

    @Autowired
    private UpbitTradePollingProcessor tradePollingProcessor;

    @Autowired
    private PollerHeartbeat pollerHeartbeat;

    private User user;
    private Coin coin;

    @BeforeEach
    void setUp() {
        user = testData.createUser();
        testData.createLinkedAccount(user, TwoFactorProvider.KAKAO);
        coin = testData.createCoin("KRW-BTC", "비트코인");
    }

    @Test
    @DisplayName("앱을 떠난 채 2차 인증을 기다리는 동안에는 로그를 남기지 않는다")
    void staysQuietWhileWaitingForDeposit() throws Exception {
        createWaitingDeposit();
        UpbitMockServer.stubJson("GET", DEPOSIT_PATH, 200, deposit("PROCESSING"));

        assertThat(logsDuring(this::pollDeposits)).isEmpty();
    }

    @Test
    @DisplayName("체결을 기다리는 동안에는 로그를 남기지 않는다")
    void staysQuietWhileWaitingForTrade() throws Exception {
        createWaitingTrade();
        UpbitMockServer.stubJson("GET", ORDER_PATH, 200, "{\"uuid\":\"order-uuid-1\",\"state\":\"wait\",\"trades\":[]}");

        assertThat(logsDuring(this::pollTrades)).isEmpty();
    }

    @Test
    @DisplayName("입금 상태를 조회하지 못하면 결제 번호와 응답 코드를 담은 ERROR 한 줄만 남긴다")
    void writesOneLineWhenDepositInquiryFails() throws Exception {
        PaymentEvent event = createWaitingDeposit();
        UpbitMockServer.stubJson("GET", DEPOSIT_PATH, 500, SERVER_ERROR);

        assertSingleErrorLine(logsDuring(this::pollDeposits), event, "HTTP 500", "server_error");
    }

    @Test
    @DisplayName("주문 상태를 조회하지 못하면 결제 번호와 응답 코드를 담은 ERROR 한 줄만 남긴다")
    void writesOneLineWhenOrderInquiryFails() throws Exception {
        PaymentEvent event = createWaitingTrade();
        UpbitMockServer.stubJson("GET", ORDER_PATH, 503, "<html>\n<h1>Service Unavailable</h1>\n</html>");

        assertSingleErrorLine(logsDuring(this::pollTrades), event, "HTTP 503", "Service Unavailable");
    }

    @Test
    @DisplayName("주문이 접수됐는지 알 수 없으면 주문과 조회의 원인을 ERROR 한 줄에 함께 남긴다")
    void writesOneLineWhenOrderIsUnconfirmed() throws Exception {
        PaymentEvent event = createWaitingDeposit();
        UpbitMockServer.stubJson("GET", DEPOSIT_PATH, 200, deposit("ACCEPTED"));
        UpbitMockServer.stubJson("POST", "/v1/orders", 500, SERVER_ERROR);
        UpbitMockServer.stubJson("GET", "/v1/order?identifier=tikkle-" + event.getId(), 502, "bad gateway");

        assertSingleErrorLine(logsDuring(this::pollDeposits), event, "HTTP 500", "HTTP 502");
    }

    @Test
    @DisplayName("연동 계좌가 없는 체결 대기 건은 기한까지 조용히 기다렸다가 확인 불가로 끝낸다")
    void endsTradeWithoutAccountOnlyAfterDeadline() throws Exception {
        User unlinked = testData.createUser();
        PaymentEvent recent = testData.createPendingTradeEvent(unlinked.getId(), coin, "order-uuid-2", Duration.ofMinutes(19));
        PaymentEvent overdue = testData.createPendingTradeEvent(unlinked.getId(), coin, "order-uuid-3", Duration.ofMinutes(21));

        List<ILoggingEvent> logs = logsDuring(this::pollTrades);

        assertThat(statusOf(recent)).isEqualTo(PaymentStatus.PENDING_TRADE);
        assertThat(statusOf(overdue)).isEqualTo(PaymentStatus.FAILED);
        assertThat(logs).singleElement().satisfies(log -> assertThat(log.getFormattedMessage()).contains("eventId: " + overdue.getId()));
        assertThat(UpbitMockServer.receivedRequests()).isEmpty();
    }

    private void assertSingleErrorLine(List<ILoggingEvent> logs, PaymentEvent event, String... causes) {
        assertThat(atLevel(logs, Level.WARN)).isEmpty();
        assertThat(atLevel(logs, Level.ERROR)).singleElement().satisfies(log -> {
            assertThat(log.getFormattedMessage()).contains("eventId: " + event.getId()).contains(causes).doesNotContain("\n");
            assertThat(log.getThrowableProxy()).isNull();
        });
    }

    private PaymentEvent createWaitingDeposit() {
        return testData.createPendingDepositEvent(user.getId(), coin, "deposit-uuid-1", JUST_REQUESTED);
    }

    private PaymentEvent createWaitingTrade() {
        return testData.createPendingTradeEvent(user.getId(), coin, "order-uuid-1", JUST_REQUESTED);
    }

    private PaymentStatus statusOf(PaymentEvent event) {
        return paymentEventRepository.findById(event.getId()).orElseThrow().getStatus();
    }

    private static String deposit(String state) {
        return "{\"uuid\":\"deposit-uuid-1\",\"state\":\"%s\",\"amount\":\"5500\"}".formatted(state);
    }

    private void pollDeposits() {
        new UpbitDepositPollingScheduler(paymentEventRepository, depositPollingProcessor, pollerHeartbeat).pollDepositStatus();
    }

    private void pollTrades() {
        new UpbitTradePollingScheduler(paymentEventRepository, tradePollingProcessor, pollerHeartbeat).pollTradeStatus();
    }
}
