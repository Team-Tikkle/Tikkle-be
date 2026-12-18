package com.tikkle.payment;

import com.tikkle.notification.entity.enums.NotificationType;
import com.tikkle.payment.entity.PaymentEvent;
import com.tikkle.payment.entity.enums.PaymentStatus;
import com.tikkle.payment.repository.PaymentEventRepository;
import com.tikkle.payment.service.OrderApprovalService;
import com.tikkle.support.IntegrationTest;
import com.tikkle.support.UpbitMockServer;
import com.tikkle.user.entity.User;
import com.tikkle.user.entity.enums.TwoFactorProvider;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MvcResult;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.Mockito.mockingDetails;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 같은 결제 건의 승인과 거절·만료가 겹칠 때 먼저 끝난 결과가 덮어써지지 않는지 확인합니다.
 * 업비트 입금 요청은 1.5초 뒤에 응답해, 승인이 업비트를 기다리는 동안 다른 요청이 끼어들게 합니다.
 */
class OrderApprovalRaceTest extends IntegrationTest {

    private static final Duration UPBIT_DELAY = Duration.ofMillis(1500);
    private static final String DEPOSIT_UUID = "deposit-uuid-1";
    private static final String DEPOSIT_RESPONSE = """
            {"type": "deposit", "uuid": "deposit-uuid-1", "currency": "KRW", "state": "PROCESSING", "amount": "5500"}
            """;

    @Autowired
    private PaymentEventRepository paymentEventRepository;

    @Autowired
    private OrderApprovalService orderApprovalService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private User owner;
    private PaymentEvent event;

    @BeforeEach
    void setUp() {
        owner = testData.createUser();
        testData.createLinkedAccount(owner, TwoFactorProvider.KAKAO);
        event = testData.createPaymentEvent(owner.getId(), PaymentStatus.PENDING_PURCHASE);
    }

    @Test
    @DisplayName("승인이 업비트를 기다리는 동안 24시간 만료가 돌아도 승인 결과가 남고 만료 알림이 가지 않는다")
    void expiryDoesNotOverwriteApprovalInProgress() throws Exception {
        jdbcTemplate.update("UPDATE payment_events SET created_at = ? WHERE id = ?",
                Timestamp.valueOf(LocalDateTime.now().minusHours(25)), event.getId());
        UpbitMockServer.enqueueJson(201, DEPOSIT_RESPONSE, UPBIT_DELAY);

        CompletableFuture<MvcResult> approval = CompletableFuture.supplyAsync(this::approve);
        awaitDepositRequestSent();
        orderApprovalService.expireStalePendingOrders();
        MvcResult approved = approval.get(10, TimeUnit.SECONDS);

        PaymentEvent saved = reload();
        assertSoftly(softly -> {
            softly.assertThat(approved.getResponse().getStatus()).as("승인 응답").isEqualTo(200);
            softly.assertThat(saved.getStatus()).as("최종 상태").isEqualTo(PaymentStatus.PENDING_DEPOSIT);
            softly.assertThat(saved.getDepositUuid()).as("입금 uuid").isEqualTo(DEPOSIT_UUID);
            softly.assertThat(expiredPushCount()).as("만료 알림 수").isZero();
            softly.assertThat(depositRequestCount()).as("업비트 입금 요청 수").isEqualTo(1);
        });
    }

    @Test
    @DisplayName("승인이 업비트를 기다리는 동안 거절하면 거절되지 않고 승인 결과가 남는다")
    void rejectDuringApprovalIsRefused() throws Exception {
        UpbitMockServer.enqueueJson(201, DEPOSIT_RESPONSE, UPBIT_DELAY);

        CompletableFuture<MvcResult> approval = CompletableFuture.supplyAsync(this::approve);
        awaitDepositRequestSent();
        MvcResult rejected = reject();
        MvcResult approved = approval.get(10, TimeUnit.SECONDS);

        PaymentEvent saved = reload();
        assertSoftly(softly -> {
            softly.assertThat(approved.getResponse().getStatus()).as("승인 응답").isEqualTo(200);
            softly.assertThat(rejected.getResponse().getStatus()).as("거절 응답").isEqualTo(400);
            softly.assertThat(contentOf(rejected)).as("거절 응답 본문").contains("PAYMENT-006");
            softly.assertThat(saved.getStatus()).as("최종 상태").isEqualTo(PaymentStatus.PENDING_DEPOSIT);
            softly.assertThat(saved.getDepositUuid()).as("입금 uuid").isEqualTo(DEPOSIT_UUID);
        });
    }

    @Test
    @DisplayName("24시간이 지난 승인 대기 건만 미투자로 끝내고 만료 알림을 보낸다")
    void expiresOnlyStalePendingPurchases() {
        PaymentEvent fresh = testData.createPaymentEvent(owner.getId(), PaymentStatus.PENDING_PURCHASE);
        jdbcTemplate.update("UPDATE payment_events SET created_at = ? WHERE id = ?",
                Timestamp.valueOf(LocalDateTime.now().minusHours(25)), event.getId());

        orderApprovalService.expireStalePendingOrders();

        PaymentEvent expired = reload();
        assertSoftly(softly -> {
            softly.assertThat(expired.getStatus()).as("24시간 지난 건").isEqualTo(PaymentStatus.NOT_INVESTED);
            softly.assertThat(expired.getReason()).as("만료 사유").contains("24시간");
            softly.assertThat(paymentEventRepository.findById(fresh.getId()).orElseThrow().getStatus())
                    .as("24시간 안 된 건").isEqualTo(PaymentStatus.PENDING_PURCHASE);
            softly.assertThat(expiredPushCount()).as("만료 알림 수").isEqualTo(1);
        });
    }

    private MvcResult approve() {
        return perform("/api/payments/{eventId}/approve");
    }

    private MvcResult reject() {
        return perform("/api/payments/{eventId}/reject");
    }

    private MvcResult perform(String path) {
        try {
            return mockMvc.perform(post(path, event.getId())
                            .header("Authorization", testData.bearerToken(owner.getId())))
                    .andReturn();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private PaymentEvent reload() {
        return paymentEventRepository.findById(event.getId()).orElseThrow();
    }

    private long expiredPushCount() {
        return mockingDetails(pushNotificationService).getInvocations().stream()
                .filter(invocation -> invocation.getArguments().length > 1
                        && invocation.getArguments()[1] == NotificationType.ORDER_EXPIRED)
                .count();
    }

    private long depositRequestCount() {
        return UpbitMockServer.receivedRequests().stream()
                .map(RecordedRequest::getPath)
                .filter(path -> path != null && path.startsWith("/v1/deposits/krw"))
                .count();
    }

    // 승인이 업비트 입금 요청을 보낼 때까지 기다린다. 이때 승인은 업비트 응답(1.5초 지연)을 기다리는 중이다
    private void awaitDepositRequestSent() throws InterruptedException {
        long until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (depositRequestCount() == 0) {
            if (System.nanoTime() > until) {
                throw new AssertionError("5초 안에 업비트 입금 요청이 오지 않았다");
            }
            Thread.sleep(10);
        }
    }

    private static String contentOf(MvcResult result) {
        try {
            return result.getResponse().getContentAsString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
