package com.tikkle.payment.scheduler;

import com.tikkle.investment.entity.Coin;
import com.tikkle.notification.entity.enums.NotificationType;
import com.tikkle.payment.entity.PaymentEvent;
import com.tikkle.payment.entity.enums.PaymentStatus;
import com.tikkle.payment.repository.PaymentEventRepository;
import com.tikkle.payment.sse.SseConnectionManager;
import com.tikkle.support.IntegrationTest;
import com.tikkle.support.RecordingSseEmitter;
import com.tikkle.support.RecordingSseEmitter.SentEvent;
import com.tikkle.support.UpbitMockServer;
import com.tikkle.user.entity.User;
import com.tikkle.user.entity.enums.TwoFactorProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;

import static com.tikkle.payment.entity.enums.PaymentStatus.FAILED;
import static com.tikkle.payment.entity.enums.PaymentStatus.INVESTED;
import static com.tikkle.payment.entity.enums.PaymentStatus.PENDING_DEPOSIT;
import static com.tikkle.payment.entity.enums.PaymentStatus.PENDING_PURCHASE;
import static com.tikkle.payment.entity.enums.PaymentStatus.PENDING_TRADE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

/**
 * 승인한 매수가 끝나거나 되돌아가는 경로마다 무엇을 기록하고 앱에 무엇을 보내는지 확인합니다.
 * SSE 이벤트의 이름과 내용은 앱과의 약속이고, 푸시는 앱을 떠난 사용자가 결과를 아는 유일한 길입니다.
 */
class PurchaseResultNotificationTest extends IntegrationTest {

    private static final String MARKET = "KRW-BTC";
    private static final String DEPOSIT_UUID = "deposit-uuid-1";
    private static final String DEPOSIT_PATH = "/v1/deposit?uuid=" + DEPOSIT_UUID;
    private static final String ORDER_UUID = "order-uuid-1";
    private static final String ORDER_PATH = "/v1/order?uuid=" + ORDER_UUID;

    private static final String WAITING_ORDER = """
            {"uuid": "order-uuid-1", "state": "wait", "market": "KRW-BTC", "trades": []}
            """;
    private static final String FILLED_ORDER = """
            {"uuid": "order-uuid-1", "state": "done", "market": "KRW-BTC", "trades": [
              {"market": "KRW-BTC", "uuid": "trade-1", "price": "75000000", "volume": "0.00007", "funds": "5250", "side": "bid"}
            ]}
            """;
    private static final String CANCELLED_ORDER = """
            {"uuid": "order-uuid-1", "state": "cancel", "market": "KRW-BTC", "trades": []}
            """;

    private static final String INVALID_KEY_REASON = "업비트 API 키 만료 또는 권한 부족(401/403)";
    private static final Map<String, Object> INVALID_KEY_DATA = data("UPBIT_INVALID_KEY", "업비트 API 키 만료 또는 권한 부족(401/403). 재연동 필요");
    private static final String INVALID_KEY_BODY = "투자를 계속하려면 업비트 API 키를 다시 연동해 주세요.";
    private static final String UNCONFIRMED_PURCHASE_BODY = "매수 결과를 확인하지 못했어요. 업비트 앱에서 주문 내역을 확인해 주세요.";
    private static final String FILLED_BODY = "비트코인 0.00007개를 매수했어요.";

    // 입금 폴러: 2차 인증 타임아웃은 입금 요청 뒤 210초, 재시도 기한은 810초. 체결 폴러: 주문 뒤 10분, 20분
    private enum Ending {
        DEPOSIT_TIMEOUT(PENDING_DEPOSIT, Duration.ofSeconds(300), () -> stubDeposit("PROCESSING"),
                PENDING_PURCHASE, "업비트 입금 2차 인증 미완료로 타임아웃(210초). PENDING_PURCHASE로 복구",
                "TIMEOUT", "업비트 2차 인증 미완료로 입금 대기 타임아웃(210초). 결제 건은 PENDING_PURCHASE로 복구되어 재승인 가능",
                NotificationType.DEPOSIT_TIMEOUT, "2차 인증 시간이 지나 투자가 승인 대기 상태로 돌아갔어요. 다시 승인해 주세요.", false),
        DEPOSIT_CANCELLED(PENDING_DEPOSIT, Duration.ofSeconds(60), () -> stubDeposit("CANCELLED"),
                PENDING_PURCHASE, "업비트 입금 취소(deposit state=CANCELLED). PENDING_PURCHASE로 복구",
                "TIMEOUT", "업비트 입금이 취소됨. 결제 건은 PENDING_PURCHASE로 복구되어 재승인 가능",
                NotificationType.DEPOSIT_FAILED, "업비트 입금이 취소되어 승인 대기 상태로 돌아갔어요. 출금된 금액은 없으며 다시 승인할 수 있어요.", false),
        DEPOSIT_REJECTED(PENDING_DEPOSIT, Duration.ofSeconds(60), () -> stubDeposit("REJECTED"),
                FAILED, "업비트 입금 거절(deposit state=REJECTED)",
                "DEPOSIT_FAILED", data("DEPOSIT_FAILED", "업비트 원화 입금이 거절됨. 출금된 원화 없음"),
                NotificationType.DEPOSIT_FAILED, "업비트 원화 입금이 거절되어 투자를 진행하지 못했어요. 출금된 금액은 없습니다.", false),
        DEPOSIT_UNCONFIRMED(PENDING_DEPOSIT, Duration.ofSeconds(900), () -> UpbitMockServer.stubJson("GET", DEPOSIT_PATH, 500, error("server_error")),
                FAILED, "입금 상태를 확인하지 못해 종결. 2차 인증을 마쳤다면 원화가 업비트에 입금됐을 수 있음",
                "FAILED", data("FAILED", "입금 상태를 확인하지 못해 종결. 업비트에서 입금 내역 확인 필요"),
                NotificationType.DEPOSIT_FAILED, "입금 여부를 확인하지 못해 투자를 중단했어요. 2차 인증을 마쳤다면 업비트에서 입금 내역을 확인해 주세요.", true),
        DEPOSIT_INVALID_KEY(PENDING_DEPOSIT, Duration.ofSeconds(60), () -> UpbitMockServer.stubJson("GET", DEPOSIT_PATH, 401, error("invalid_access_key")),
                FAILED, INVALID_KEY_REASON,
                "UPBIT_INVALID_KEY", INVALID_KEY_DATA,
                NotificationType.UPBIT_INVALID_KEY, INVALID_KEY_BODY, false),
        ORDER_REJECTED(PENDING_DEPOSIT, Duration.ofSeconds(60), () -> stubFailingOrder(400, "insufficient_funds_bid", 404),
                FAILED, "업비트 매수 주문 접수 실패. 입금된 원화는 업비트 계좌에 잔류",
                "TRADE_FAILED", data("TRADE_FAILED", "업비트 매수 주문 접수 실패. 입금된 원화는 업비트 계좌에 잔류"),
                NotificationType.TRADE_FAILED, "매수 주문이 접수되지 못했어요. 입금된 원화는 업비트 계좌에 있습니다.", false),
        ORDER_UNCONFIRMED(PENDING_DEPOSIT, Duration.ofSeconds(900), () -> stubFailingOrder(500, "server_error", 500),
                FAILED, "매수 주문 결과를 확인하지 못해 종결. 체결됐거나 원화가 업비트 계좌에 남아 있을 수 있음",
                "FAILED", data("FAILED", UNCONFIRMED_PURCHASE_BODY),
                NotificationType.TRADE_FAILED, UNCONFIRMED_PURCHASE_BODY, true),
        FILLED_IMMEDIATELY(PENDING_DEPOSIT, Duration.ofSeconds(60), () -> stubAcceptedOrder(FILLED_ORDER),
                INVESTED, null,
                "SUCCESS", filledData("시장가 매수 체결 완료"),
                NotificationType.TRADE_SUCCESS, FILLED_BODY, false),
        ORDER_NOT_FILLED_YET(PENDING_DEPOSIT, Duration.ofSeconds(60), () -> stubAcceptedOrder(WAITING_ORDER),
                PENDING_TRADE, null,
                "PENDING_TRADE", data("PENDING_TRADE", "주문 접수됨. 5초 내 체결이 확인되지 않아 비동기 추적으로 전환. 스트림 종료되며 최종 결과는 결제 내역 재조회로 확인 필요"),
                null, null, false),

        FILLED_LATER(PENDING_TRADE, Duration.ofMinutes(3), () -> UpbitMockServer.stubJson("GET", ORDER_PATH, 200, FILLED_ORDER),
                INVESTED, null,
                "SUCCESS", filledData("지연 체결 완료(state=done)"),
                NotificationType.TRADE_SUCCESS, FILLED_BODY, true),
        ENDED_WITHOUT_FILLS(PENDING_TRADE, Duration.ofMinutes(3), () -> UpbitMockServer.stubJson("GET", ORDER_PATH, 200, CANCELLED_ORDER),
                FAILED, "주문 state=cancel 이나 체결 수량 0. 입금된 원화는 업비트 계좌에 잔류",
                "TRADE_FAILED", data("TRADE_FAILED", "매수가 체결되지 않았어요. 입금된 원화는 업비트 계좌에 있습니다."),
                NotificationType.TRADE_FAILED, "매수가 체결되지 않았어요. 입금된 원화는 업비트 계좌에 있습니다.", true),
        TRADE_TIMEOUT(PENDING_TRADE, Duration.ofMinutes(11), Ending::stubOrderCancelledOnTimeout,
                FAILED, "매수 주문 10분 타임아웃으로 주문 취소. 입금된 원화는 업비트 계좌에 잔류",
                "TRADE_FAILED", data("TRADE_FAILED", "매수 주문 10분 타임아웃으로 취소. 입금된 원화는 업비트 계좌에 잔류"),
                NotificationType.TRADE_TIMEOUT, "10분간 체결되지 않아 주문을 취소했어요. 입금된 원화는 업비트 계좌에 있습니다.", true),
        TRADE_UNCONFIRMED(PENDING_TRADE, Duration.ofMinutes(21), () -> UpbitMockServer.stubJson("GET", ORDER_PATH, 500, error("server_error")),
                FAILED, "주문 상태를 확인하지 못해 종결. 체결됐거나 미체결 주문이 남아 있을 수 있음",
                "FAILED", data("FAILED", UNCONFIRMED_PURCHASE_BODY),
                NotificationType.TRADE_FAILED, UNCONFIRMED_PURCHASE_BODY, true),
        TRADE_INVALID_KEY(PENDING_TRADE, Duration.ofMinutes(3), () -> UpbitMockServer.stubJson("GET", ORDER_PATH, 401, error("invalid_access_key")),
                FAILED, INVALID_KEY_REASON,
                "UPBIT_INVALID_KEY", INVALID_KEY_DATA,
                NotificationType.UPBIT_INVALID_KEY, INVALID_KEY_BODY, true);

        private final PaymentStatus from;
        private final Duration elapsed;
        private final Runnable upbitResponses;
        private final PaymentStatus to;
        private final String reason;
        private final SentEvent sse;
        private final NotificationType pushType;
        private final String pushBody;
        // 앱이 화면을 켜 두고 있어 SSE 로 전달했어도 푸시를 보내는지
        private final boolean pushEvenIfDelivered;

        Ending(PaymentStatus from, Duration elapsed, Runnable upbitResponses, PaymentStatus to, String reason,
               String sseName, Object sseData, NotificationType pushType, String pushBody, boolean pushEvenIfDelivered) {
            this.from = from;
            this.elapsed = elapsed;
            this.upbitResponses = upbitResponses;
            this.to = to;
            this.reason = reason;
            this.sse = new SentEvent(sseName, sseData);
            this.pushType = pushType;
            this.pushBody = pushBody;
            this.pushEvenIfDelivered = pushEvenIfDelivered;
        }

        private static void stubOrderCancelledOnTimeout() {
            UpbitMockServer.stubJson("GET", ORDER_PATH, 200, WAITING_ORDER);
            UpbitMockServer.stubJson("GET", ORDER_PATH, 200, CANCELLED_ORDER);
            UpbitMockServer.stubJson("DELETE", ORDER_PATH, 200, WAITING_ORDER);
        }
    }

    @Autowired
    private UpbitDepositPollingProcessor depositPollingProcessor;

    @Autowired
    private UpbitTradePollingProcessor tradePollingProcessor;

    @Autowired
    private PaymentEventRepository paymentEventRepository;

    @Autowired
    private SseConnectionManager sseConnectionManager;

    private User user;
    private Coin coin;
    private Long connectedEventId;

    @BeforeEach
    void setUp() {
        user = testData.createUser();
        testData.createLinkedAccount(user, TwoFactorProvider.KAKAO);
        coin = testData.createCoin(MARKET, "비트코인");
    }

    @AfterEach
    void removeLeftoverConnection() {
        // 연결 관리자는 모든 테스트가 함께 쓰므로, 테스트가 만든 연결을 남기지 않는다
        if (connectedEventId != null) {
            sseConnectionManager.complete(connectedEventId);
        }
    }

    @ParameterizedTest(name = "{0}")
    @DisplayName("앱을 떠난 사용자에게는 결과를 기록하고 푸시로 알린다")
    @EnumSource(Ending.class)
    void notifiesByPushWhenAppIsAway(Ending ending) {
        PaymentEvent event = pendingEvent(ending, coin);
        ending.upbitResponses.run();

        poll(ending);

        assertRecorded(event, ending);
        assertPushed(event, ending, ending.pushType != null);
    }

    @ParameterizedTest(name = "{0}")
    @DisplayName("화면을 켜 둔 사용자에게는 SSE로 알리고 연결을 닫으며, 정해진 경우에만 푸시도 보낸다")
    @EnumSource(Ending.class)
    void notifiesBySseWhenAppIsOpen(Ending ending) {
        PaymentEvent event = pendingEvent(ending, coin);
        RecordingSseEmitter connection = openConnection(event);
        ending.upbitResponses.run();

        poll(ending);

        assertRecorded(event, ending);
        assertThat(connection.sentEvents()).containsExactly(ending.sse);
        assertThat(connection.isCompleted()).isTrue();
        assertPushed(event, ending, ending.pushEvenIfDelivered);
    }

    @Test
    @DisplayName("체결됐지만 매수할 코인 정보가 없으면 실패로 기록하고 SSE와 푸시로 모두 알린다")
    void notifiesWhenCoinIsMissing() {
        PaymentEvent event = pendingEvent(Ending.FILLED_LATER, null);
        RecordingSseEmitter connection = openConnection(event);
        UpbitMockServer.stubJson("GET", ORDER_PATH, 200, FILLED_ORDER);

        poll(Ending.FILLED_LATER);

        PaymentEvent saved = reload(event);
        String body = "매수 처리에 실패했어요. 입금된 원화는 업비트 계좌에 있습니다.";
        assertThat(saved.getStatus()).isEqualTo(FAILED);
        assertThat(saved.getReason()).isEqualTo("targetCoin 정보 누락으로 체결 반영 불가");
        assertThat(connection.sentEvents()).containsExactly(new SentEvent("TRADE_FAILED", data("TRADE_FAILED", body)));
        assertThat(connection.isCompleted()).isTrue();
        verify(pushNotificationService).send(user.getId(), NotificationType.TRADE_FAILED, body, event.getId());
        verifyNoMoreInteractions(pushNotificationService);
    }

    @Test
    @DisplayName("2차 인증을 기다리는 동안에는 진행 중이라고 알리고 연결을 닫지 않는다")
    void keepsConnectionOpenWhileWaiting() {
        PaymentEvent event = testData.createPendingDepositEvent(user.getId(), coin, DEPOSIT_UUID, Duration.ofSeconds(60));
        RecordingSseEmitter connection = openConnection(event);
        stubDeposit("PROCESSING");

        pollDeposits();

        assertThat(reload(event).getStatus()).isEqualTo(PENDING_DEPOSIT);
        assertThat(connection.sentEvents()).containsExactly(new SentEvent("PROCESSING", "업비트 입금 2차 인증 대기 중"));
        assertThat(connection.isCompleted()).isFalse();
        verifyNoInteractions(pushNotificationService);
    }

    private void assertRecorded(PaymentEvent event, Ending ending) {
        PaymentEvent saved = reload(event);
        assertThat(saved.getStatus()).isEqualTo(ending.to);
        assertThat(saved.getReason()).isEqualTo(ending.reason);
        if (ending.to == PENDING_PURCHASE) {
            // 다시 승인할 수 있도록 이전 입금 요청의 흔적을 지운다
            assertThat(saved.getDepositUuid()).isNull();
            assertThat(saved.getDepositRequestedAt()).isNull();
        }
    }

    private void assertPushed(PaymentEvent event, Ending ending, boolean pushed) {
        if (pushed) {
            verify(pushNotificationService).send(user.getId(), ending.pushType, ending.pushBody, event.getId());
        }
        verifyNoMoreInteractions(pushNotificationService);
    }

    private PaymentEvent pendingEvent(Ending ending, Coin targetCoin) {
        return ending.from == PENDING_DEPOSIT
                ? testData.createPendingDepositEvent(user.getId(), targetCoin, DEPOSIT_UUID, ending.elapsed)
                : testData.createPendingTradeEvent(user.getId(), targetCoin, ORDER_UUID, ending.elapsed);
    }

    /**
     * 운영과 같은 경로로 폴러를 한 주기 돌립니다. 스프링 컨텍스트의 스케줄러는 가짜라 직접 만들어 씁니다.
     */
    private void poll(Ending ending) {
        if (ending.from == PENDING_DEPOSIT) {
            pollDeposits();
        } else {
            new UpbitTradePollingScheduler(paymentEventRepository, tradePollingProcessor, pollerHeartbeat).pollTradeStatus();
        }
    }

    private void pollDeposits() {
        new UpbitDepositPollingScheduler(paymentEventRepository, depositPollingProcessor, pollerHeartbeat).pollDepositStatus();
    }

    /**
     * 보낸 이벤트를 확인할 수 있는 연결을 연결 관리자에 넣습니다.
     */
    @SuppressWarnings("unchecked")
    private RecordingSseEmitter openConnection(PaymentEvent event) {
        RecordingSseEmitter emitter = new RecordingSseEmitter();
        Map<Long, SseEmitter> emitters = (Map<Long, SseEmitter>) ReflectionTestUtils.getField(sseConnectionManager, "emitters");
        emitters.put(event.getId(), emitter);
        connectedEventId = event.getId();
        return emitter;
    }

    private PaymentEvent reload(PaymentEvent event) {
        return paymentEventRepository.findById(event.getId()).orElseThrow();
    }

    private static void stubDeposit(String state) {
        UpbitMockServer.stubJson("GET", DEPOSIT_PATH, 200, """
                {"type": "deposit", "uuid": "deposit-uuid-1", "currency": "KRW", "state": "%s", "amount": "5500"}
                """.formatted(state));
    }

    /**
     * 입금은 도착했지만 매수 주문이 실패합니다. 이어지는 식별자 조회는 결제 건 번호를 미리 알 수 없어 순서로 응답을 넣습니다.
     */
    private static void stubFailingOrder(int orderStatus, String errorName, int lookupStatus) {
        stubDeposit("ACCEPTED");
        UpbitMockServer.stubJson("POST", "/v1/orders", orderStatus, error(errorName));
        UpbitMockServer.enqueueJson(lookupStatus, error("order_not_found"));
    }

    private static void stubAcceptedOrder(String orderState) {
        stubDeposit("ACCEPTED");
        UpbitMockServer.stubJson("POST", "/v1/orders", 201, WAITING_ORDER);
        UpbitMockServer.stubJson("GET", ORDER_PATH, 200, orderState);
    }

    private static String error(String name) {
        return """
                {"error": {"name": "%s", "message": "테스트용 오류입니다."}}
                """.formatted(name);
    }

    private static Map<String, Object> data(String status, String message) {
        return Map.of("status", status, "message", message);
    }

    private static Map<String, Object> filledData(String message) {
        return Map.of(
                "status", "SUCCESS",
                "message", message,
                "targetCoinName", "비트코인",
                "investedVolume", new BigDecimal("0.00007"),
                "investedPrice", new BigDecimal("75000000.0000"));
    }
}
