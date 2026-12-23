package com.tikkle.payment;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.tikkle.payment.entity.PaymentEvent;
import com.tikkle.payment.entity.enums.PaymentCategory;
import com.tikkle.payment.entity.enums.PaymentStatus;
import com.tikkle.payment.entity.enums.RuleType;
import com.tikkle.support.IntegrationTest;
import com.tikkle.support.PaymentIngestRequests;
import com.tikkle.support.UpbitMockServer;
import com.tikkle.user.entity.User;
import com.tikkle.user.entity.enums.TwoFactorProvider;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;

import java.util.List;

import static com.tikkle.support.LogRecorder.atLevel;
import static com.tikkle.support.LogRecorder.logsDuring;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 예상한 거절은 ERROR 로 남지 않는지 확인합니다. 정상 거절이 ERROR 로 쌓이면 운영 오류 알람이 거짓으로 울립니다.
 */
class PaymentRefusalLogTest extends IntegrationTest {

    @Autowired
    private PaymentIngestRequests ingestRequests;

    @Test
    @DisplayName("타겟 카드가 아닌 결제를 거절할 때 스택 없이 거절 사유만 남긴다")
    void writesCardMismatchAsWarning() throws Exception {
        User user = createLinkedUser();
        testData.createSpareChangeRule(user, PaymentCategory.CAFE, RuleType.ROUND_UP_10000);
        String body = ingestRequests.body(user.getId(), "KBANK", "9999", "스타벅스", 4_500, "tx-card-mismatch");

        List<ILoggingEvent> logs = logsDuring(() -> mockMvc.perform(ingestRequests.signed(body)).andExpect(status().isConflict()));

        assertRefusedWithoutError(logs, "transactionId: tx-card-mismatch");
    }

    @Test
    @DisplayName("투자 규칙이 없는 사용자의 결제를 거절할 때 스택 없이 거절 사유만 남긴다")
    void writesMissingRuleAsWarning() throws Exception {
        User user = createLinkedUser();
        String body = ingestRequests.body(user.getId(), "KBANK", "1234", "스타벅스", 4_500, "tx-no-rule");

        List<ILoggingEvent> logs = logsDuring(() -> mockMvc.perform(ingestRequests.signed(body)).andExpect(status().isNotFound()));

        assertRefusedWithoutError(logs, "transactionId: tx-no-rule");
    }

    @Test
    @DisplayName("업비트가 입금 요청에 답하지 못하면 결제 번호와 응답 코드를 담은 ERROR 한 줄만 남긴다")
    void writesOneLineWhenDepositRequestFails() throws Exception {
        User user = createLinkedUser();
        PaymentEvent event = testData.createPaymentEvent(user.getId(), PaymentStatus.PENDING_PURCHASE);
        UpbitMockServer.enqueueJson(500, "{\"error\":{\"name\":\"server_error\"}}");

        List<ILoggingEvent> logs = logsDuring(() -> approve(user, event));

        assertThat(atLevel(logs, Level.ERROR)).singleElement().satisfies(log -> {
            assertThat(log.getFormattedMessage()).contains("eventId: " + event.getId(), "HTTP 500");
            assertThat(log.getThrowableProxy()).isNull();
        });
    }

    @Test
    @DisplayName("업비트 키가 만료된 사용자의 승인은 ERROR 로 남기지 않는다")
    void writesInvalidKeyAsWarning() throws Exception {
        User user = createLinkedUser();
        PaymentEvent event = testData.createPaymentEvent(user.getId(), PaymentStatus.PENDING_PURCHASE);
        UpbitMockServer.enqueueJson(401, "{\"error\":{\"name\":\"expired_access_key\"}}");

        List<ILoggingEvent> logs = logsDuring(() -> approve(user, event));

        assertRefusedWithoutError(logs, "eventId: " + event.getId());
    }

    private void assertRefusedWithoutError(List<ILoggingEvent> logs, String expected) {
        assertThat(atLevel(logs, Level.ERROR)).isEmpty();
        assertThat(atLevel(logs, Level.WARN)).filteredOn(log -> log.getFormattedMessage().contains(expected)).singleElement();
        assertThat(logs).allSatisfy(log -> assertThat(log.getThrowableProxy()).isNull());
    }

    private User createLinkedUser() {
        User user = testData.createUser();
        testData.createLinkedAccount(user, TwoFactorProvider.KAKAO);
        return user;
    }

    private void approve(User user, PaymentEvent event) throws Exception {
        mockMvc.perform(post("/api/payments/{eventId}/approve", event.getId())
                .header(HttpHeaders.AUTHORIZATION, testData.bearerToken(user.getId())));
    }
}
