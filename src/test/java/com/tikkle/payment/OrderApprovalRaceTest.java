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
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MvcResult;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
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
 * 승인 진행 중 표시(입금 요청 시작 시각)는 DB 값을 직접 바꿔 오래된 표시와 막 걸린 표시를 만듭니다.
 */
class OrderApprovalRaceTest extends IntegrationTest {

    private static final Duration UPBIT_DELAY = Duration.ofMillis(1500);
    private static final String DEPOSIT_UUID = "deposit-uuid-1";
    private static final String DEPOSIT_RESPONSE = """
            {"type": "deposit", "uuid": "deposit-uuid-1", "currency": "KRW", "state": "PROCESSING", "amount": "5500"}
            """;
    private static final String SERVER_ERROR = """
            {"error": {"name": "server_error", "message": "일시적인 오류입니다."}}
            """;
    // MySQL 이 NOWAIT 잠금 요청을 바로 실패시킬 때의 오류 번호(ER_LOCK_NOWAIT)
    private static final int ER_LOCK_NOWAIT = 3572;

    @Autowired
    private PaymentEventRepository paymentEventRepository;

    @Autowired
    private OrderApprovalService orderApprovalService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private DataSource dataSource;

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
        createdHoursAgo(event, 25);
        UpbitMockServer.enqueueJson(201, DEPOSIT_RESPONSE, UPBIT_DELAY);

        CompletableFuture<MvcResult> approval = CompletableFuture.supplyAsync(() -> approve(event));
        awaitDepositRequestSent();
        orderApprovalService.expireStalePendingOrders();
        MvcResult approved = approval.get(10, TimeUnit.SECONDS);

        PaymentEvent saved = reload(event);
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

        CompletableFuture<MvcResult> approval = CompletableFuture.supplyAsync(() -> approve(event));
        awaitDepositRequestSent();
        MvcResult rejected = reject(event);
        MvcResult approved = approval.get(10, TimeUnit.SECONDS);

        PaymentEvent saved = reload(event);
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
        createdHoursAgo(event, 25);

        orderApprovalService.expireStalePendingOrders();

        PaymentEvent expired = reload(event);
        assertSoftly(softly -> {
            softly.assertThat(expired.getStatus()).as("24시간 지난 건").isEqualTo(PaymentStatus.NOT_INVESTED);
            softly.assertThat(expired.getReason()).as("만료 사유").contains("24시간");
            softly.assertThat(reload(fresh).getStatus()).as("24시간 안 된 건").isEqualTo(PaymentStatus.PENDING_PURCHASE);
            softly.assertThat(expiredPushCount()).as("만료 알림 수").isEqualTo(1);
        });
    }

    @Test
    @DisplayName("승인이 업비트를 기다리는 동안 같은 건을 다시 승인하면 기다리지 않고 바로 거절된다")
    void secondApprovalIsRefusedWithoutWaiting() throws Exception {
        UpbitMockServer.enqueueJson(201, DEPOSIT_RESPONSE, UPBIT_DELAY);
        long start = System.nanoTime();

        CompletableFuture<Long> firstDoneAt = CompletableFuture.supplyAsync(() -> {
            approve(event);
            return elapsedMillis(start);
        });
        awaitDepositRequestSent();
        MvcResult second = approve(event);
        long secondDoneAt = elapsedMillis(start);
        long firstDone = firstDoneAt.get(10, TimeUnit.SECONDS);

        PaymentEvent saved = reload(event);
        assertSoftly(softly -> {
            softly.assertThat(second.getResponse().getStatus()).as("두 번째 승인 응답").isEqualTo(400);
            softly.assertThat(contentOf(second)).as("두 번째 승인 응답 본문").contains("PAYMENT-006");
            softly.assertThat(secondDoneAt)
                    .as("두 번째 승인이 끝난 시각(ms)은 첫 승인이 끝난 시각(%dms)보다 앞선다", firstDone)
                    .isLessThan(firstDone);
            softly.assertThat(depositRequestCount()).as("업비트 입금 요청 수").isEqualTo(1);
            softly.assertThat(saved.getStatus()).as("최종 상태").isEqualTo(PaymentStatus.PENDING_DEPOSIT);
        });
    }

    @Test
    @DisplayName("승인이 업비트 응답을 기다리는 동안 결제 건의 행을 잠그지 않는다")
    void approvalDoesNotLockRowWhileWaitingForUpbit() throws Exception {
        UpbitMockServer.enqueueJson(201, DEPOSIT_RESPONSE, UPBIT_DELAY);
        HikariPoolMXBean pool = dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean();

        CompletableFuture<MvcResult> approval = CompletableFuture.supplyAsync(() -> approve(event));
        awaitDepositRequestSent();
        // 업비트 응답은 입금 요청이 도착하고 1.5초 뒤에 온다. 그중 0.7초 동안 사용 중 연결 수의 최댓값을 재고, 이어서 행 잠금을 시도한다
        int maxActive = maxActiveConnections(pool, Duration.ofMillis(700));
        boolean locked = isRowLocked(event.getId());
        MvcResult approved = approval.get(10, TimeUnit.SECONDS);

        assertSoftly(softly -> {
            softly.assertThat(approved.getResponse().getStatus()).as("승인 응답").isEqualTo(200);
            softly.assertThat(locked).as("업비트를 기다리는 동안 결제 건 행이 잠겨 있음").isFalse();
            // OSIV 가 켜져 있어 승인 요청은 응답이 끝날 때까지 연결 1개를 쥔다. OSIV 를 끄면 0 이 된다
            softly.assertThat(maxActive).as("업비트를 기다리는 동안 사용 중인 DB 연결 수").isEqualTo(1);
        });
    }

    @Test
    @DisplayName("업비트 입금 요청이 실패하면 승인 진행 중 표시를 지워 바로 다시 승인할 수 있다")
    void failedDepositRequestCanBeApprovedAgainRightAway() {
        UpbitMockServer.enqueueJson(500, SERVER_ERROR);
        UpbitMockServer.enqueueJson(201, DEPOSIT_RESPONSE);

        MvcResult failed = approve(event);
        PaymentEvent afterFailure = reload(event);
        MvcResult retried = approve(event);

        PaymentEvent saved = reload(event);
        assertSoftly(softly -> {
            softly.assertThat(failed.getResponse().getStatus()).as("첫 승인 응답").isGreaterThanOrEqualTo(500);
            softly.assertThat(afterFailure.getStatus()).as("실패 뒤 상태").isEqualTo(PaymentStatus.PENDING_PURCHASE);
            softly.assertThat(afterFailure.getDepositRequestedAt()).as("실패 뒤 승인 진행 중 표시").isNull();
            softly.assertThat(retried.getResponse().getStatus()).as("다시 승인한 응답").isEqualTo(200);
            softly.assertThat(saved.getStatus()).as("최종 상태").isEqualTo(PaymentStatus.PENDING_DEPOSIT);
            softly.assertThat(saved.getDepositUuid()).as("입금 uuid").isEqualTo(DEPOSIT_UUID);
        });
    }

    @Test
    @DisplayName("승인 진행 중 표시가 30초 안이면 같은 건의 승인·거절·만료가 결제 건을 바꾸지 못한다")
    void recentApprovalMarkBlocksOtherTransitions() {
        createdHoursAgo(event, 25);
        markApprovalStartedSecondsAgo(event, 5);

        MvcResult approved = approve(event);
        MvcResult rejected = reject(event);
        orderApprovalService.expireStalePendingOrders();

        PaymentEvent saved = reload(event);
        assertSoftly(softly -> {
            softly.assertThat(approved.getResponse().getStatus()).as("승인 응답").isEqualTo(400);
            softly.assertThat(contentOf(approved)).as("승인 응답 본문").contains("PAYMENT-006");
            softly.assertThat(rejected.getResponse().getStatus()).as("거절 응답").isEqualTo(400);
            softly.assertThat(depositRequestCount()).as("업비트 입금 요청 수").isZero();
            softly.assertThat(saved.getStatus()).as("최종 상태").isEqualTo(PaymentStatus.PENDING_PURCHASE);
            softly.assertThat(expiredPushCount()).as("만료 알림 수").isZero();
        });
    }

    @Test
    @DisplayName("승인 진행 중 표시가 30초를 넘으면 효력이 없어 다시 승인·거절·만료할 수 있다")
    void staleApprovalMarkDoesNotBlock() {
        PaymentEvent toReject = testData.createPaymentEvent(owner.getId(), PaymentStatus.PENDING_PURCHASE);
        PaymentEvent toExpire = testData.createPaymentEvent(owner.getId(), PaymentStatus.PENDING_PURCHASE);
        createdHoursAgo(toExpire, 25);
        markApprovalStartedSecondsAgo(event, 31);
        markApprovalStartedSecondsAgo(toReject, 31);
        markApprovalStartedSecondsAgo(toExpire, 31);
        UpbitMockServer.enqueueJson(201, DEPOSIT_RESPONSE);

        MvcResult approved = approve(event);
        MvcResult rejected = reject(toReject);
        orderApprovalService.expireStalePendingOrders();

        assertSoftly(softly -> {
            softly.assertThat(approved.getResponse().getStatus()).as("승인 응답").isEqualTo(200);
            softly.assertThat(reload(event).getStatus()).as("승인한 건").isEqualTo(PaymentStatus.PENDING_DEPOSIT);
            softly.assertThat(rejected.getResponse().getStatus()).as("거절 응답").isEqualTo(200);
            softly.assertThat(reload(toReject).getStatus()).as("거절한 건").isEqualTo(PaymentStatus.NOT_INVESTED);
            softly.assertThat(reload(toExpire).getStatus()).as("만료한 건").isEqualTo(PaymentStatus.NOT_INVESTED);
            softly.assertThat(expiredPushCount()).as("만료 알림 수").isEqualTo(1);
        });
    }

    private MvcResult approve(PaymentEvent target) {
        return perform("/api/payments/{eventId}/approve", target);
    }

    private MvcResult reject(PaymentEvent target) {
        return perform("/api/payments/{eventId}/reject", target);
    }

    private MvcResult perform(String path, PaymentEvent target) {
        try {
            return mockMvc.perform(post(path, target.getId())
                            .header("Authorization", testData.bearerToken(owner.getId())))
                    .andReturn();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private void createdHoursAgo(PaymentEvent target, int hours) {
        jdbcTemplate.update("UPDATE payment_events SET created_at = ? WHERE id = ?",
                Timestamp.valueOf(LocalDateTime.now().minusHours(hours)), target.getId());
    }

    private void markApprovalStartedSecondsAgo(PaymentEvent target, int seconds) {
        jdbcTemplate.update("UPDATE payment_events SET deposit_requested_at = ? WHERE id = ?",
                Timestamp.valueOf(LocalDateTime.now().minusSeconds(seconds)), target.getId());
    }

    private PaymentEvent reload(PaymentEvent target) {
        return paymentEventRepository.findById(target.getId()).orElseThrow();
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

    private static long elapsedMillis(long startNanos) {
        return Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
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

    private boolean isRowLocked(Long eventId) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT id FROM payment_events WHERE id = ? FOR UPDATE NOWAIT")) {
                statement.setLong(1, eventId);
                statement.executeQuery().close();
                return false;
            } catch (SQLException e) {
                if (e.getErrorCode() == ER_LOCK_NOWAIT) {
                    return true;
                }
                throw e;
            } finally {
                connection.rollback();
                connection.setAutoCommit(true);
            }
        }
    }
}
