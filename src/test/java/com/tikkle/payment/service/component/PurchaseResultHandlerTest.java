package com.tikkle.payment.service.component;

import com.tikkle.investment.entity.Coin;
import com.tikkle.investment.repository.PortfolioRepository;
import com.tikkle.payment.entity.PaymentEvent;
import com.tikkle.payment.entity.enums.PaymentStatus;
import com.tikkle.payment.repository.PaymentEventRepository;
import com.tikkle.payment.repository.PollingTarget;
import com.tikkle.payment.sse.SseConnectionManager;
import com.tikkle.support.IntegrationTest;
import com.tikkle.support.RecordingSseEmitter;
import com.tikkle.upbit.service.UpbitTradeService.TradeResult;
import com.tikkle.user.entity.User;
import com.tikkle.user.entity.enums.TwoFactorProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 매수 결과를 기록하지 못했을 때와 그 사이 결제 건이 바뀌었을 때, 잘못된 기록이나 알림이 나가지 않는지 확인합니다.
 * 경로마다 무엇을 알리는지는 폴러를 돌려 보는 테스트가 확인합니다.
 */
class PurchaseResultHandlerTest extends IntegrationTest {

    private static final String MARKET = "KRW-BTC";
    private static final String COIN_NAME = "비트코인";
    private static final TradeResult FILLED = new TradeResult(new BigDecimal("75000000"), new BigDecimal("0.00007"), "order-uuid-1", false);

    @Autowired
    private PurchaseResultHandler purchaseResultHandler;

    @Autowired
    private PaymentEventRepository paymentEventRepository;

    @Autowired
    private PortfolioRepository portfolioRepository;

    @Autowired
    private SseConnectionManager sseConnectionManager;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private User user;
    private Coin coin;
    private Long connectedEventId;

    @BeforeEach
    void setUp() {
        user = testData.createUser();
        testData.createLinkedAccount(user, TwoFactorProvider.KAKAO);
        coin = testData.createCoin(MARKET, COIN_NAME);
    }

    @AfterEach
    void removeLeftoverConnection() {
        if (connectedEventId != null) {
            sseConnectionManager.complete(connectedEventId);
        }
    }

    @ParameterizedTest(name = "{0}")
    @DisplayName("체결을 기록하지 못하면 앱에 완료를 알리지 않고 연결도 그대로 둔다")
    @EnumSource(value = PaymentStatus.class, names = {"PENDING_DEPOSIT", "PENDING_TRADE"})
    void doesNotNotifyWhenRecordingFails(PaymentStatus status) {
        PollingTarget target = waitingTarget(status);
        RecordingSseEmitter connection = openConnection(target);

        jdbcTemplate.execute("ALTER TABLE payment_events ADD CONSTRAINT reject_status CHECK (status <> 'INVESTED')");
        try {
            assertThatThrownBy(() -> purchaseResultHandler.complete(target, MARKET, COIN_NAME, FILLED, "시장가 매수 체결 완료"));
        } finally {
            jdbcTemplate.execute("ALTER TABLE payment_events DROP CHECK reject_status");
        }

        assertThat(statusOf(target)).isEqualTo(status);
        assertThat(portfolioRepository.findByUserIdAndMarket(user.getId(), MARKET)).isEmpty();
        assertThat(connection.sentEvents()).isEmpty();
        assertThat(connection.isCompleted()).isFalse();
        verifyNoInteractions(pushNotificationService);
    }

    @Test
    @DisplayName("주기를 시작할 때 읽은 뒤 이미 체결로 기록된 건은 실패로 덮어쓰지 않고 알리지도 않는다")
    void doesNotOverwriteInvestedEvent() {
        PollingTarget target = waitingTarget(PaymentStatus.PENDING_TRADE);
        changeStatus(target, PaymentStatus.INVESTED);

        purchaseResultHandler.end(target, PurchaseEnding.EXECUTION_UNCONFIRMED);

        assertThat(statusOf(target)).isEqualTo(PaymentStatus.INVESTED);
        verifyNoInteractions(pushNotificationService);
    }

    @Test
    @DisplayName("이미 끝난 건에 체결이 다시 전달돼도 보유 수량을 더하지 않는다")
    void doesNotAddHoldingsForFinishedEvent() {
        PollingTarget target = waitingTarget(PaymentStatus.PENDING_TRADE);
        changeStatus(target, PaymentStatus.FAILED);

        purchaseResultHandler.complete(target, MARKET, COIN_NAME, FILLED, "지연 체결 완료(state=done)");

        assertThat(statusOf(target)).isEqualTo(PaymentStatus.FAILED);
        assertThat(portfolioRepository.findByUserIdAndMarket(user.getId(), MARKET)).isEmpty();
        verifyNoInteractions(pushNotificationService);
    }

    @Test
    @DisplayName("주기 도중 탈퇴해 지워진 건은 아무것도 알리지 않고 넘어간다")
    void ignoresDeletedEvent() {
        PollingTarget target = waitingTarget(PaymentStatus.PENDING_DEPOSIT);
        paymentEventRepository.deleteById(target.eventId());

        purchaseResultHandler.end(target, PurchaseEnding.DEPOSIT_REJECTED);

        verifyNoInteractions(pushNotificationService);
    }

    private PollingTarget waitingTarget(PaymentStatus status) {
        PaymentEvent event = status == PaymentStatus.PENDING_DEPOSIT
                ? testData.createPendingDepositEvent(user.getId(), coin, "deposit-uuid-1", Duration.ofSeconds(60))
                : testData.createPendingTradeEvent(user.getId(), coin, "order-uuid-1", Duration.ofMinutes(3));
        return paymentEventRepository.findPollingTargets(status).stream()
                .filter(target -> target.eventId().equals(event.getId()))
                .findFirst().orElseThrow();
    }

    private void changeStatus(PollingTarget target, PaymentStatus status) {
        jdbcTemplate.update("UPDATE payment_events SET status = ? WHERE id = ?", status.name(), target.eventId());
    }

    private PaymentStatus statusOf(PollingTarget target) {
        return paymentEventRepository.findById(target.eventId()).orElseThrow().getStatus();
    }

    /**
     * 보낸 이벤트를 확인할 수 있는 연결을 연결 관리자에 넣습니다.
     */
    @SuppressWarnings("unchecked")
    private RecordingSseEmitter openConnection(PollingTarget target) {
        RecordingSseEmitter emitter = new RecordingSseEmitter();
        Map<Long, SseEmitter> emitters = (Map<Long, SseEmitter>) ReflectionTestUtils.getField(sseConnectionManager, "emitters");
        emitters.put(target.eventId(), emitter);
        connectedEventId = target.eventId();
        return emitter;
    }
}
