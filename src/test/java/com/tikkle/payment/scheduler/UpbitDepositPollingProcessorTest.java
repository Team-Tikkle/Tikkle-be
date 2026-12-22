package com.tikkle.payment.scheduler;

import com.tikkle.investment.entity.Coin;
import com.tikkle.investment.repository.PortfolioRepository;
import com.tikkle.notification.entity.enums.NotificationType;
import com.tikkle.payment.entity.PaymentEvent;
import com.tikkle.payment.entity.enums.PaymentStatus;
import com.tikkle.payment.repository.PaymentEventRepository;
import com.tikkle.payment.sse.SseConnectionManager;
import com.tikkle.support.IntegrationTest;
import com.tikkle.support.UpbitMockServer;
import com.tikkle.user.entity.User;
import com.tikkle.user.entity.enums.TwoFactorProvider;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 입금 폴러가 입금 대기 한 건을 어떻게 판정하는지 업비트 대역 서버로 확인합니다.
 * 입금 요청 뒤 지난 시간은 요청 시각을 과거로 돌려서 만듭니다.
 */
class UpbitDepositPollingProcessorTest extends IntegrationTest {

    private static final String MARKET = "KRW-BTC";
    private static final String DEPOSIT_UUID = "deposit-uuid-1";
    private static final String DEPOSIT_PATH = "/v1/deposit?uuid=" + DEPOSIT_UUID;
    private static final String ORDER_UUID = "order-uuid-1";
    private static final String ORDER_PATH = "/v1/order?uuid=" + ORDER_UUID;

    // 2차 인증 타임아웃은 입금 요청 뒤 210초, 확인 재시도 기한은 그 뒤 10분이다
    private static final Duration BEFORE_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration AFTER_TIMEOUT = Duration.ofSeconds(300);
    private static final Duration AFTER_RETRY_LIMIT = Duration.ofSeconds(900);

    // 업비트 클라이언트의 읽기 제한은 5초다
    private static final Duration SLOWER_THAN_READ_TIMEOUT = Duration.ofSeconds(6);

    private static final String DEPOSIT_WAITING = """
            {"type": "deposit", "uuid": "deposit-uuid-1", "currency": "KRW", "state": "PROCESSING", "amount": "5500"}
            """;
    private static final String DEPOSIT_ACCEPTED = """
            {"type": "deposit", "uuid": "deposit-uuid-1", "currency": "KRW", "state": "ACCEPTED", "amount": "5500"}
            """;
    private static final String ORDER_ACCEPTED = """
            {"uuid": "order-uuid-1", "side": "bid", "ord_type": "price", "state": "wait", "market": "KRW-BTC"}
            """;
    private static final String ORDER_DONE_FILLED = """
            {"uuid": "order-uuid-1", "state": "done", "market": "KRW-BTC", "trades": [
              {"market": "KRW-BTC", "uuid": "trade-1", "price": "75000000", "volume": "0.00007", "funds": "5250", "side": "bid"}
            ]}
            """;
    private static final String ORDER_NOT_FOUND = """
            {"error": {"name": "order_not_found", "message": "주문을 찾지 못했습니다."}}
            """;
    private static final String SERVER_ERROR = """
            {"error": {"name": "server_error", "message": "일시적인 오류입니다."}}
            """;
    private static final String TOO_MANY_REQUESTS = """
            {"error": {"name": "too_many_requests", "message": "요청 수 제한을 초과했습니다."}}
            """;
    private static final String INVALID_KEY = """
            {"error": {"name": "invalid_access_key", "message": "잘못된 엑세스 키입니다."}}
            """;
    private static final String INSUFFICIENT_FUNDS = """
            {"error": {"name": "insufficient_funds_bid", "message": "주문 가능한 금액(KRW)이 부족합니다."}}
            """;
    private static final String DUPLICATED_IDENTIFIER = """
            {"error": {"name": "duplicated_identifier", "message": "이미 사용 중인 identifier입니다."}}
            """;
    private static final String MARKET_OFFLINE = """
            {"error": {"name": "market_offline", "message": "시스템 점검 중입니다. 점검이 완료된 후에 다시 시도해주세요."}}
            """;
    private static final String OUT_OF_SCOPE = """
            {"error": {"name": "out_of_scope", "message": "권한이 부족합니다."}}
            """;

    @Autowired
    private UpbitDepositPollingProcessor depositPollingProcessor;

    @Autowired
    private PaymentEventRepository paymentEventRepository;

    @Autowired
    private PortfolioRepository portfolioRepository;

    @Autowired
    private SseConnectionManager sseConnectionManager;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private User user;
    private Coin coin;
    private Long eventIdWithConnection;

    @BeforeEach
    void setUp() {
        user = testData.createUser();
        testData.createLinkedAccount(user, TwoFactorProvider.KAKAO);
        coin = testData.createCoin(MARKET, "비트코인");
    }

    @AfterEach
    void removeLeftoverConnection() {
        // 연결 관리자는 모든 테스트가 함께 쓰므로, 테스트가 만든 연결을 남기지 않는다
        if (eventIdWithConnection != null) {
            sseConnectionManager.complete(eventIdWithConnection);
        }
    }

    @ParameterizedTest(name = "입금 요청 뒤 {0}초")
    @DisplayName("입금이 도착하면 2차 인증 타임아웃이 지났더라도 매수 주문을 내고, 체결되면 투자 완료로 기록한다")
    @ValueSource(ints = {60, 300})
    void buysWhenDepositArrives(int elapsedSeconds) {
        PaymentEvent event = pendingDeposit(Duration.ofSeconds(elapsedSeconds));
        UpbitMockServer.stubJson("GET", DEPOSIT_PATH, 200, DEPOSIT_ACCEPTED);
        stubOrderFilled();

        depositPollingProcessor.processEvent(event.getId());

        assertInvested(event);
        List<RecordedRequest> orderRequests = requestsTo("POST", "/v1/orders");
        assertThat(orderRequests).hasSize(1);
        assertThat(orderRequests.get(0).getBody().readUtf8()).contains("tikkle-" + event.getId()).contains(MARKET);
    }

    @Test
    @DisplayName("입금이 거절되면 실패로 기록하고 출금된 금액이 없다고 알린다")
    void failsWhenDepositIsRejected() {
        PaymentEvent event = pendingDeposit(BEFORE_TIMEOUT);
        UpbitMockServer.stubJson("GET", DEPOSIT_PATH, 200, """
                {"type": "deposit", "uuid": "deposit-uuid-1", "currency": "KRW", "state": "REJECTED", "amount": "5500"}
                """);

        depositPollingProcessor.processEvent(event.getId());

        PaymentEvent saved = reload(event);
        assertThat(saved.getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(saved.getReason()).contains("입금 거절");
        verify(pushNotificationService).send(eq(user.getId()), eq(NotificationType.DEPOSIT_FAILED), contains("출금된 금액은 없습니다"), eq(event.getId()));
        assertThat(requestsTo("POST", "/v1/orders")).isEmpty();
    }

    @Test
    @DisplayName("2차 인증을 기다리는 중이고 타임아웃 전이면 그대로 두고 다음 주기를 기다린다")
    void keepsWaitingForTwoFactorAuth() {
        PaymentEvent event = pendingDeposit(BEFORE_TIMEOUT);
        UpbitMockServer.stubJson("GET", DEPOSIT_PATH, 200, DEPOSIT_WAITING);

        depositPollingProcessor.processEvent(event.getId());

        assertStillPendingDeposit(event);
    }

    @Test
    @DisplayName("입금이 도착하지 않은 채 타임아웃이 지나면 승인 대기로 되돌리고 다시 승인하라고 알린다")
    void revertsWhenTwoFactorAuthTimesOut() {
        PaymentEvent event = pendingDeposit(AFTER_TIMEOUT);
        UpbitMockServer.stubJson("GET", DEPOSIT_PATH, 200, DEPOSIT_WAITING);

        depositPollingProcessor.processEvent(event.getId());

        PaymentEvent saved = reload(event);
        assertThat(saved.getStatus()).isEqualTo(PaymentStatus.PENDING_PURCHASE);
        assertThat(saved.getDepositUuid()).isNull();
        verify(pushNotificationService).send(eq(user.getId()), eq(NotificationType.DEPOSIT_TIMEOUT), anyString(), eq(event.getId()));
    }

    @Test
    @DisplayName("입금은 도착했지만 업비트가 매수 주문을 거절하면 실패로 기록하고 원화가 업비트에 남았다고 알린다")
    void failsWhenOrderIsRejected() {
        PaymentEvent event = pendingDeposit(BEFORE_TIMEOUT);
        UpbitMockServer.stubJson("GET", DEPOSIT_PATH, 200, DEPOSIT_ACCEPTED);
        UpbitMockServer.stubJson("POST", "/v1/orders", 400, INSUFFICIENT_FUNDS);
        UpbitMockServer.stubJson("GET", identifierPath(event), 404, ORDER_NOT_FOUND);

        depositPollingProcessor.processEvent(event.getId());

        PaymentEvent saved = reload(event);
        assertThat(saved.getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(saved.getReason()).contains("매수 주문 접수 실패");
        verify(pushNotificationService).send(eq(user.getId()), eq(NotificationType.TRADE_FAILED), contains("업비트 계좌"), eq(event.getId()));
    }

    @Test
    @DisplayName("주문 요청과 주문 조회가 모두 시간 초과되면 그대로 두고, 다음 주기에 접수된 주문을 찾아 이어서 처리한다")
    void findsAcceptedOrderAfterBothCallsTimeOut() {
        PaymentEvent event = pendingDeposit(BEFORE_TIMEOUT);
        UpbitMockServer.stubJson("GET", DEPOSIT_PATH, 200, DEPOSIT_ACCEPTED);
        // 업비트에는 주문이 접수됐지만 클라이언트의 읽기 제한(5초) 안에 답이 오지 않는다
        UpbitMockServer.enqueueJson(201, ORDER_ACCEPTED, SLOWER_THAN_READ_TIMEOUT);
        UpbitMockServer.enqueueJson(200, ORDER_ACCEPTED, SLOWER_THAN_READ_TIMEOUT);

        depositPollingProcessor.processEvent(event.getId());
        assertWaitingForOrderResult(event);

        UpbitMockServer.stubJson("POST", "/v1/orders", 400, DUPLICATED_IDENTIFIER);
        UpbitMockServer.stubJson("GET", identifierPath(event), 200, ORDER_ACCEPTED);
        UpbitMockServer.stubJson("GET", ORDER_PATH, 200, ORDER_DONE_FILLED);

        depositPollingProcessor.processEvent(event.getId());
        assertInvested(event);
        assertHeldQuantity("0.00007");
    }

    @ParameterizedTest(name = "주문 응답 {0}")
    @DisplayName("주문 요청이 일시적으로 실패하면 실패로 확정하지 않고 다음 주기에 같은 식별자로 다시 주문한다")
    @ValueSource(ints = {500, 503, 429})
    void ordersAgainWithSameIdentifierWhenOrderFailsTemporarily(int status) {
        PaymentEvent event = pendingDeposit(BEFORE_TIMEOUT);
        UpbitMockServer.stubJson("GET", DEPOSIT_PATH, 200, DEPOSIT_ACCEPTED);
        UpbitMockServer.stubJson("POST", "/v1/orders", status, status == 429 ? TOO_MANY_REQUESTS : SERVER_ERROR);
        UpbitMockServer.stubJson("GET", identifierPath(event), 404, ORDER_NOT_FOUND);
        stubOrderFilled();

        depositPollingProcessor.processEvent(event.getId());
        assertWaitingForOrderResult(event);

        depositPollingProcessor.processEvent(event.getId());
        assertInvested(event);
        assertThat(requestsTo("POST", "/v1/orders"))
                .hasSize(2)
                .allSatisfy(request -> assertThat(request.getBody().readUtf8()).contains("tikkle-" + event.getId()));
    }

    @Test
    @DisplayName("업비트가 주문을 거절했어도 접수된 주문이 있는지 조회하지 못하면 실패로 확정하지 않는다")
    void keepsWaitingWhenOrderLookupFailsAfterRejection() {
        PaymentEvent event = pendingDeposit(BEFORE_TIMEOUT);
        UpbitMockServer.stubJson("GET", DEPOSIT_PATH, 200, DEPOSIT_ACCEPTED);
        UpbitMockServer.stubJson("POST", "/v1/orders", 400, INSUFFICIENT_FUNDS);
        UpbitMockServer.stubJson("GET", identifierPath(event), 500, SERVER_ERROR);

        depositPollingProcessor.processEvent(event.getId());

        assertWaitingForOrderResult(event);
    }

    @Test
    @DisplayName("식별자는 이미 쓰였는데 주문이 조회되지 않으면 업비트가 처리 중일 수 있으므로 다음 주기를 기다린다")
    void keepsWaitingWhenIdentifierIsUsedButOrderIsNotFound() {
        PaymentEvent event = pendingDeposit(BEFORE_TIMEOUT);
        UpbitMockServer.stubJson("GET", DEPOSIT_PATH, 200, DEPOSIT_ACCEPTED);
        UpbitMockServer.stubJson("POST", "/v1/orders", 400, DUPLICATED_IDENTIFIER);
        UpbitMockServer.stubJson("GET", identifierPath(event), 404, ORDER_NOT_FOUND);

        depositPollingProcessor.processEvent(event.getId());

        assertWaitingForOrderResult(event);
    }

    @Test
    @DisplayName("재시도 기한이 지나도록 주문 접수 여부를 확인하지 못하면 원화 위치를 단정하지 않고 주문 내역을 확인하라고 알린다")
    void closesAsUnconfirmedWhenOrderResultStaysUnknown() {
        PaymentEvent event = pendingDeposit(AFTER_RETRY_LIMIT);
        UpbitMockServer.stubJson("GET", DEPOSIT_PATH, 200, DEPOSIT_ACCEPTED);
        UpbitMockServer.stubJson("POST", "/v1/orders", 500, SERVER_ERROR);
        UpbitMockServer.stubJson("GET", identifierPath(event), 500, SERVER_ERROR);

        depositPollingProcessor.processEvent(event.getId());

        PaymentEvent saved = reload(event);
        assertThat(saved.getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(saved.getReason()).contains("확인하지 못해").doesNotContain("업비트 계좌에 잔류");
        verify(pushNotificationService).send(eq(user.getId()), eq(NotificationType.TRADE_FAILED), contains("주문 내역을 확인"), eq(event.getId()));
    }

    @Test
    @DisplayName("업비트 점검으로 주문이 거절되면 키 만료로 처리하지 않고 다음 주기를 기다린다")
    void keepsWaitingWhenUpbitIsUnderMaintenance() {
        PaymentEvent event = pendingDeposit(BEFORE_TIMEOUT);
        UpbitMockServer.stubJson("GET", DEPOSIT_PATH, 200, DEPOSIT_ACCEPTED);
        UpbitMockServer.stubJson("POST", "/v1/orders", 403, MARKET_OFFLINE);
        UpbitMockServer.stubJson("GET", identifierPath(event), 404, ORDER_NOT_FOUND);

        depositPollingProcessor.processEvent(event.getId());

        assertWaitingForOrderResult(event);
    }

    @Test
    @DisplayName("주문 권한이 없는 키면 실패로 기록하고 키를 다시 연동하라고 알린다")
    void failsWhenKeyHasNoOrderPermission() {
        PaymentEvent event = pendingDeposit(BEFORE_TIMEOUT);
        UpbitMockServer.stubJson("GET", DEPOSIT_PATH, 200, DEPOSIT_ACCEPTED);
        UpbitMockServer.stubJson("POST", "/v1/orders", 403, OUT_OF_SCOPE);

        depositPollingProcessor.processEvent(event.getId());

        assertThat(reload(event).getStatus()).isEqualTo(PaymentStatus.FAILED);
        verify(pushNotificationService).send(eq(user.getId()), eq(NotificationType.UPBIT_INVALID_KEY), anyString(), eq(event.getId()));
    }

    @Test
    @DisplayName("DB 연결이 잠시 모자라도 2차 인증을 기다리는 건을 실패로 기록하지 않는다")
    void keepsWaitingWhenDatabaseConnectionsRunOut() throws Exception {
        PaymentEvent event = pendingDeposit(BEFORE_TIMEOUT);
        UpbitMockServer.stubJson("GET", DEPOSIT_PATH, 200, DEPOSIT_WAITING);

        CompletableFuture<Void> release = holdAllConnections(Duration.ofSeconds(4));
        try {
            depositPollingProcessor.processEvent(event.getId());
        } catch (RuntimeException e) {
            // 스케줄러가 잡아 로그로 남기고 다음 주기에 다시 처리한다
        }
        release.get(10, TimeUnit.SECONDS);

        assertStillPendingDeposit(event);
    }

    @Test
    @DisplayName("체결된 매수를 기록하지 못하면 다음 주기에 다시 기록하고 보유 수량은 한 번만 더한다")
    void recordsInvestmentOnceAfterRecordingFails() {
        PaymentEvent event = pendingDeposit(BEFORE_TIMEOUT);
        UpbitMockServer.stubJson("GET", DEPOSIT_PATH, 200, DEPOSIT_ACCEPTED);
        UpbitMockServer.stubJson("POST", "/v1/orders", 201, ORDER_ACCEPTED);
        UpbitMockServer.stubJson("POST", "/v1/orders", 400, DUPLICATED_IDENTIFIER);
        UpbitMockServer.stubJson("GET", identifierPath(event), 200, ORDER_DONE_FILLED);
        UpbitMockServer.stubJson("GET", ORDER_PATH, 200, ORDER_DONE_FILLED);

        processWhileStatusCannotBeSaved(event, PaymentStatus.INVESTED);
        // 푸시는 커밋된 뒤에만 나가므로, 저장에 실패한 주기의 발송 요청은 실제로는 나가지 않는다
        clearInvocations(pushNotificationService);
        assertWaitingForOrderResult(event);

        depositPollingProcessor.processEvent(event.getId());
        assertInvested(event);
        assertHeldQuantity("0.00007");
    }

    @Test
    @DisplayName("재시도 기한이 지나도록 매수 결과를 기록하지 못하면 보유 수량을 남기지 않고 주문 내역을 확인하라고 알린다")
    void closesAsUnconfirmedWhenRecordingKeepsFailingAfterOrder() {
        PaymentEvent event = pendingDeposit(AFTER_RETRY_LIMIT);
        UpbitMockServer.stubJson("GET", DEPOSIT_PATH, 200, DEPOSIT_ACCEPTED);
        stubOrderFilled();

        processWhileStatusCannotBeSaved(event, PaymentStatus.INVESTED);

        PaymentEvent saved = reload(event);
        assertThat(saved.getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(saved.getReason()).contains("매수 주문 결과를 확인하지 못해");
        assertThat(portfolioRepository.findByUserIdAndMarket(user.getId(), MARKET)).isEmpty();
        verify(pushNotificationService).send(eq(user.getId()), eq(NotificationType.TRADE_FAILED), contains("주문 내역을 확인"), eq(event.getId()));
    }

    @Test
    @DisplayName("재시도 기한이 지나도록 입금 전 단계의 오류가 이어지면 입금 내역을 확인하라고 알린다")
    void closesAsUnconfirmedWhenRecordingKeepsFailingBeforeDeposit() {
        PaymentEvent event = pendingDeposit(AFTER_RETRY_LIMIT);
        UpbitMockServer.stubJson("GET", DEPOSIT_PATH, 200, DEPOSIT_WAITING);

        processWhileStatusCannotBeSaved(event, PaymentStatus.PENDING_PURCHASE);

        PaymentEvent saved = reload(event);
        assertThat(saved.getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(saved.getReason()).contains("입금 상태를 확인하지 못해");
        verify(pushNotificationService).send(eq(user.getId()), eq(NotificationType.DEPOSIT_FAILED), contains("입금 내역을 확인"), eq(event.getId()));
    }

    @ParameterizedTest(name = "입금 요청 뒤 {0}초")
    @DisplayName("입금이 취소되면 타임아웃을 기다리지 않고 승인 대기로 되돌려 다시 승인할 수 있게 한다")
    @ValueSource(ints = {60, 300})
    void revertsWhenDepositIsCancelled(int elapsedSeconds) {
        PaymentEvent event = pendingDeposit(Duration.ofSeconds(elapsedSeconds));
        UpbitMockServer.stubJson("GET", DEPOSIT_PATH, 200, """
                {"type": "deposit", "uuid": "deposit-uuid-1", "currency": "KRW", "state": "CANCELLED", "amount": "5500"}
                """);

        depositPollingProcessor.processEvent(event.getId());

        PaymentEvent saved = reload(event);
        assertThat(saved.getStatus()).isEqualTo(PaymentStatus.PENDING_PURCHASE);
        assertThat(saved.getDepositUuid()).isNull();
        assertThat(saved.getReason()).contains("입금 취소");
        verify(pushNotificationService).send(eq(user.getId()), eq(NotificationType.DEPOSIT_FAILED), contains("다시 승인"), eq(event.getId()));
        assertThat(requestsTo("POST", "/v1/orders")).isEmpty();
    }

    @Test
    @DisplayName("업비트가 401을 주면 실패로 기록하고 키를 다시 연동하라고 알린다")
    void failsWithInvalidKey() {
        PaymentEvent event = pendingDeposit(BEFORE_TIMEOUT);
        UpbitMockServer.stubJson("GET", DEPOSIT_PATH, 401, INVALID_KEY);

        depositPollingProcessor.processEvent(event.getId());

        PaymentEvent saved = reload(event);
        assertThat(saved.getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(saved.getReason()).contains("401");
        verify(pushNotificationService).send(eq(user.getId()), eq(NotificationType.UPBIT_INVALID_KEY), anyString(), eq(event.getId()));
    }

    @ParameterizedTest(name = "업비트 응답 {0}")
    @DisplayName("입금 상태 조회가 일시적으로 실패하면 실패로 확정하지 않고 다음 주기를 기다린다")
    @ValueSource(ints = {500, 503, 429})
    void keepsWaitingWhenInquiryFails(int status) {
        PaymentEvent event = pendingDeposit(BEFORE_TIMEOUT);
        UpbitMockServer.stubJson("GET", DEPOSIT_PATH, status, status == 429 ? TOO_MANY_REQUESTS : SERVER_ERROR);

        depositPollingProcessor.processEvent(event.getId());

        assertStillPendingDeposit(event);
    }

    @Test
    @DisplayName("타임아웃이 지난 뒤에도 입금 상태 조회가 실패하면 승인 대기로 되돌리지 않고 다음 주기를 기다린다")
    void keepsWaitingWhenInquiryFailsAfterTimeout() {
        PaymentEvent event = pendingDeposit(AFTER_TIMEOUT);
        UpbitMockServer.stubJson("GET", DEPOSIT_PATH, 500, SERVER_ERROR);

        depositPollingProcessor.processEvent(event.getId());

        assertStillPendingDeposit(event);
    }

    @Test
    @DisplayName("입금 상태 조회가 실패했다가 회복되면 회복된 조회 결과로 매수를 진행한다")
    void buysAfterInquiryRecovers() {
        PaymentEvent event = pendingDeposit(BEFORE_TIMEOUT);
        UpbitMockServer.stubJson("GET", DEPOSIT_PATH, 500, SERVER_ERROR);
        UpbitMockServer.stubJson("GET", DEPOSIT_PATH, 200, DEPOSIT_ACCEPTED);
        stubOrderFilled();

        depositPollingProcessor.processEvent(event.getId());
        assertStillPendingDeposit(event);

        depositPollingProcessor.processEvent(event.getId());
        assertInvested(event);
    }

    @Test
    @DisplayName("재시도 기한이 지나도록 입금 상태 조회가 실패하면 확인 불가로 종결하고 업비트에서 확인하라고 알린다")
    void closesAsUnconfirmedWhenInquiryKeepsFailing() {
        PaymentEvent event = pendingDeposit(AFTER_RETRY_LIMIT);
        UpbitMockServer.stubJson("GET", DEPOSIT_PATH, 500, SERVER_ERROR);

        depositPollingProcessor.processEvent(event.getId());

        PaymentEvent saved = reload(event);
        assertThat(saved.getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(saved.getReason()).contains("확인하지 못해");
        verify(pushNotificationService).send(eq(user.getId()), eq(NotificationType.DEPOSIT_FAILED), contains("확인하지 못해"), eq(event.getId()));
        assertThat(requestsTo("POST", "/v1/orders")).isEmpty();
    }

    @Test
    @DisplayName("닫힌 SSE 연결이 남아 있어도 2차 인증을 기다리는 건을 실패로 만들지 않는다")
    void keepsWaitingWhenSseConnectionIsAlreadyClosed() {
        PaymentEvent event = pendingDeposit(BEFORE_TIMEOUT);
        leaveClosedConnection(event);
        UpbitMockServer.stubJson("GET", DEPOSIT_PATH, 200, DEPOSIT_WAITING);

        depositPollingProcessor.processEvent(event.getId());

        assertStillPendingDeposit(event);
    }

    @Test
    @DisplayName("닫힌 SSE 연결이 남아 있어도 체결된 매수를 투자 완료로 기록하고 푸시로 알린다")
    void recordsInvestmentWhenSseConnectionIsAlreadyClosed() {
        PaymentEvent event = pendingDeposit(BEFORE_TIMEOUT);
        leaveClosedConnection(event);
        UpbitMockServer.stubJson("GET", DEPOSIT_PATH, 200, DEPOSIT_ACCEPTED);
        stubOrderFilled();

        depositPollingProcessor.processEvent(event.getId());

        assertInvested(event);
    }

    @Test
    @DisplayName("실패 사유가 컬럼 길이보다 길어도 실패 기록이 저장된다")
    void storesFailureEvenWhenReasonIsLong() {
        PaymentEvent event = pendingDeposit(BEFORE_TIMEOUT);

        event.failInvestment("매수 실패: " + "사유".repeat(150));
        paymentEventRepository.save(event);

        PaymentEvent saved = reload(event);
        assertThat(saved.getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(saved.getReason()).startsWith("매수 실패").hasSize(255);
    }

    @Test
    @DisplayName("입금 거절을 실패로 기록하는 동안 DB 연결을 하나만 쓴다")
    void recordsDepositFailureWithOneConnection() throws Exception {
        PaymentEvent event = pendingDeposit(BEFORE_TIMEOUT);
        HikariPoolMXBean pool = dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean();
        int maxActive;

        // 테스트가 다른 연결로 행을 잠가 실패 기록의 UPDATE 를 1초 붙잡아 두고, 그동안 사용 중 연결 수를 잰다
        try (Connection blocker = dataSource.getConnection()) {
            blocker.setAutoCommit(false);
            try (PreparedStatement statement = blocker.prepareStatement("SELECT id FROM payment_events WHERE id = ? FOR UPDATE")) {
                statement.setLong(1, event.getId());
                statement.executeQuery().close();
            }
            CompletableFuture<Void> failure = CompletableFuture.runAsync(() -> depositPollingProcessor.handleDepositFailed(event.getId()));
            maxActive = maxActiveConnections(pool, Duration.ofSeconds(1));
            blocker.commit();
            blocker.setAutoCommit(true);
            failure.get(10, TimeUnit.SECONDS);
        }

        PaymentEvent saved = reload(event);
        int usedByFailure = maxActive - 1;
        assertSoftly(softly -> {
            softly.assertThat(usedByFailure).as("실패 기록이 쓴 DB 연결 수(테스트가 잠금에 쓴 연결 제외)").isEqualTo(1);
            softly.assertThat(saved.getStatus()).as("최종 상태").isEqualTo(PaymentStatus.FAILED);
            softly.assertThat(saved.getReason()).as("실패 사유").contains("입금 거절");
        });
    }

    private static int maxActiveConnections(HikariPoolMXBean pool, Duration window) throws InterruptedException {
        int maxActive = 0;
        long until = System.nanoTime() + window.toNanos();
        while (System.nanoTime() < until) {
            maxActive = Math.max(maxActive, pool.getActiveConnections());
            Thread.sleep(20);
        }
        return maxActive;
    }

    /**
     * 연결 풀의 연결을 모두 빌려 두었다가 정한 시간이 지나면 다른 스레드에서 돌려줍니다.
     */
    private CompletableFuture<Void> holdAllConnections(Duration duration) throws SQLException {
        List<Connection> held = new ArrayList<>();
        int poolSize = dataSource.unwrap(HikariDataSource.class).getMaximumPoolSize();
        for (int i = 0; i < poolSize; i++) {
            held.add(dataSource.getConnection());
        }
        return CompletableFuture.runAsync(() -> {
            for (Connection connection : held) {
                try {
                    connection.close();
                } catch (SQLException e) {
                    throw new IllegalStateException(e);
                }
            }
        }, CompletableFuture.delayedExecutor(duration.toMillis(), TimeUnit.MILLISECONDS));
    }

    /**
     * 결제 건을 정한 상태로 바꾸는 UPDATE 만 실패하게 해 두고 한 주기를 처리합니다.
     */
    private void processWhileStatusCannotBeSaved(PaymentEvent event, PaymentStatus status) {
        jdbcTemplate.execute("ALTER TABLE payment_events ADD CONSTRAINT reject_status CHECK (status <> '" + status + "')");
        try {
            depositPollingProcessor.processEvent(event.getId());
        } finally {
            jdbcTemplate.execute("ALTER TABLE payment_events DROP CHECK reject_status");
        }
    }

    private String identifierPath(PaymentEvent event) {
        return "/v1/order?identifier=tikkle-" + event.getId();
    }

    private PaymentEvent pendingDeposit(Duration elapsed) {
        return testData.createPendingDepositEvent(user.getId(), coin, DEPOSIT_UUID, elapsed);
    }

    private void stubOrderFilled() {
        UpbitMockServer.stubJson("POST", "/v1/orders", 201, ORDER_ACCEPTED);
        UpbitMockServer.stubJson("GET", ORDER_PATH, 200, ORDER_DONE_FILLED);
    }

    /**
     * 이미 닫혔지만 연결 관리자에 아직 남아 있는 SSE 연결을 만듭니다.
     * 연결이 닫히면 관리자에서 지우는 콜백이 비동기로 돌기 때문에, 닫힌 직후에는 이런 상태가 잠시 생깁니다.
     */
    private void leaveClosedConnection(PaymentEvent event) {
        eventIdWithConnection = event.getId();
        sseConnectionManager.createEmitter(event.getId()).complete();
    }

    private PaymentEvent reload(PaymentEvent event) {
        return paymentEventRepository.findById(event.getId()).orElseThrow();
    }

    private List<RecordedRequest> requestsTo(String method, String path) {
        return UpbitMockServer.receivedRequests().stream()
                .filter(request -> method.equals(request.getMethod()) && path.equals(request.getPath()))
                .toList();
    }

    private void assertInvested(PaymentEvent event) {
        PaymentEvent saved = reload(event);
        assertThat(saved.getStatus()).isEqualTo(PaymentStatus.INVESTED);
        assertThat(saved.getInvestedVolume()).isEqualByComparingTo("0.00007");
        assertThat(saved.getInvestedPrice()).isEqualByComparingTo("75000000");
        assertThat(portfolioRepository.findByUserIdAndMarket(user.getId(), MARKET)).isPresent();
        verify(pushNotificationService).send(eq(user.getId()), eq(NotificationType.TRADE_SUCCESS), anyString(), eq(event.getId()));
    }

    private void assertHeldQuantity(String expected) {
        assertThat(portfolioRepository.findByUserIdAndMarket(user.getId(), MARKET).orElseThrow().getQuantity())
                .isEqualByComparingTo(expected);
    }

    // 주문을 냈지만 결과를 몰라 다음 주기를 기다리는 상태
    private void assertWaitingForOrderResult(PaymentEvent event) {
        PaymentEvent saved = reload(event);
        assertThat(saved.getStatus()).isEqualTo(PaymentStatus.PENDING_DEPOSIT);
        assertThat(saved.getDepositUuid()).isEqualTo(DEPOSIT_UUID);
        assertThat(saved.getReason()).isNull();
        assertThat(portfolioRepository.findByUserIdAndMarket(user.getId(), MARKET)).isEmpty();
        verifyNoInteractions(pushNotificationService);
        assertThat(requestsTo("POST", "/v1/orders")).hasSize(1);
    }

    private void assertStillPendingDeposit(PaymentEvent event) {
        PaymentEvent saved = reload(event);
        assertThat(saved.getStatus()).isEqualTo(PaymentStatus.PENDING_DEPOSIT);
        assertThat(saved.getDepositUuid()).isEqualTo(DEPOSIT_UUID);
        assertThat(saved.getReason()).isNull();
        verifyNoInteractions(pushNotificationService);
        assertThat(requestsTo("POST", "/v1/orders")).isEmpty();
    }
}
