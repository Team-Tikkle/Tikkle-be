package com.tikkle.payment;

import com.tikkle.payment.entity.PaymentEvent;
import com.tikkle.payment.entity.enums.PaymentStatus;
import com.tikkle.payment.sse.SseConnectionManager;
import com.tikkle.support.IntegrationTest;
import com.tikkle.user.entity.User;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * 진행 상황을 구독하면 지금 상태를 먼저 알려 주는지 확인합니다.
 * 2차 인증을 하고 앱으로 돌아온 사용자는 그 사이 확정된 결과를 이 이벤트로 받습니다.
 */
class OrderStreamCurrentStatusTest extends IntegrationTest {

    @Autowired
    private SseConnectionManager sseConnectionManager;

    @ParameterizedTest(name = "{0} → {1}")
    @DisplayName("구독하면 지금 상태에 맞는 이벤트를 보내고, 더 기다릴 것이 없으면 연결을 닫는다")
    @CsvSource(delimiter = '|', textBlock = """
            PENDING_DEPOSIT  | PROCESSING    | 업비트 입금 2차 인증 대기 중          | false
            PENDING_PURCHASE | TIMEOUT       | PENDING_PURCHASE 상태로 재승인 가능  | true
            PENDING_TRADE    | PENDING_TRADE | "status":"PENDING_TRADE"           | true
            INVESTED         | SUCCESS       | "targetCoinName":"코인"             | true
            FAILED           | FAILED        | "status":"FAILED"                  | true
            NOT_INVESTED     | CLOSED        | "status":"CLOSED"                  | true
            """, quoteCharacter = '\'')
    void sendsCurrentStatusOnSubscribe(PaymentStatus status, String event, String data, boolean closed) throws Exception {
        User owner = testData.createUser();
        PaymentEvent paymentEvent = testData.createPaymentEvent(owner.getId(), status);

        MockHttpServletResponse response = mockMvc.perform(get("/api/payments/{eventId}/stream", paymentEvent.getId())
                .header(HttpHeaders.AUTHORIZATION, testData.bearerToken(owner.getId()))).andReturn().getResponse();

        String stream = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(stream).contains("event:CONNECTED").contains("event:" + event + "\n").contains(data);
        assertThat(sseConnectionManager.send(paymentEvent.getId(), "PROCESSING", "연결 확인")).isEqualTo(!closed);
        sseConnectionManager.complete(paymentEvent.getId());
    }
}
