package com.tikkle.payment;

import com.tikkle.payment.dto.response.AiClassificationResponse;
import com.tikkle.payment.entity.PaymentEvent;
import com.tikkle.payment.entity.enums.PaymentCategory;
import com.tikkle.payment.entity.enums.PaymentStatus;
import com.tikkle.payment.entity.enums.RuleType;
import com.tikkle.payment.sse.SseConnectionManager;
import com.tikkle.support.IntegrationTest;
import com.tikkle.support.PaymentIngestRequests;
import com.tikkle.user.entity.User;
import com.tikkle.user.entity.enums.TwoFactorProvider;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MvcResult;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;

/**
 * 요청이 DB 연결을 트랜잭션 동안만 쓰고, 다른 것을 기다리는 동안에는 쥐지 않는지 확인합니다.
 * 연결은 풀에 있는 만큼뿐이라, 기다리는 요청이 하나씩 쥐고 있으면 상관없는 API 까지 연결을 기다리게 됩니다.
 * 매수 승인이 업비트를 기다리는 동안의 연결 수는 {@link OrderApprovalRaceTest} 가 확인합니다.
 */
class DbConnectionUsageTest extends IntegrationTest {

    @Autowired
    private DataSource dataSource;

    @Autowired
    private SseConnectionManager sseConnectionManager;

    @Autowired
    private PaymentIngestRequests ingestRequests;

    private final Map<Long, MvcResult> openStreams = new LinkedHashMap<>();
    private HikariDataSource pool;
    private User owner;

    @BeforeEach
    void setUp() throws SQLException {
        pool = dataSource.unwrap(HikariDataSource.class);
        owner = testData.createUser();
    }

    @AfterEach
    void closeStreams() throws Exception {
        for (Map.Entry<Long, MvcResult> stream : openStreams.entrySet()) {
            sseConnectionManager.complete(stream.getKey());
            mockMvc.perform(asyncDispatch(stream.getValue()));
        }
    }

    @Test
    @DisplayName("결제 진행 상황 구독이 연결 풀 크기만큼 열려 있어도 DB 연결을 쥐지 않아 다른 API 가 응답한다")
    void openStreamsDoNotHoldConnections() throws Exception {
        for (int i = 0; i < pool.getMaximumPoolSize(); i++) {
            subscribe(testData.createPaymentEvent(owner.getId(), PaymentStatus.PENDING_DEPOSIT));
        }

        int activeConnections = activeConnections();
        MockHttpServletResponse feed = getPaymentFeed();

        assertSoftly(softly -> {
            softly.assertThat(activeConnections).as("구독이 열려 있는 동안 사용 중인 DB 연결 수").isZero();
            softly.assertThat(feed.getStatus()).as("결제 피드 응답 코드").isEqualTo(200);
        });
    }

    @Test
    @DisplayName("결제 수신이 AI 가맹점 분류를 기다리는 동안 DB 연결을 쥐지 않는다")
    void paymentDoesNotHoldConnectionWhileClassifying() throws Exception {
        testData.createLinkedAccount(owner, TwoFactorProvider.KAKAO);
        testData.createSpareChangeRule(owner, PaymentCategory.CAFE, RuleType.ROUND_UP_10000);
        testData.createCoin("KRW-BTC", "비트코인");
        AtomicInteger activeConnections = new AtomicInteger(-1);
        doAnswer(invocation -> {
            activeConnections.set(activeConnections());
            return new AiClassificationResponse("동네카페", PaymentCategory.CAFE);
        }).when(aiClassificationService).classify(anyString());

        String body = ingestRequests.body(owner.getId(), "KBANK", "1234", "동네카페 역삼점", 4_500, "tx-classification-test");
        MockHttpServletResponse response = mockMvc.perform(ingestRequests.signed(body)).andReturn().getResponse();

        assertSoftly(softly -> {
            softly.assertThat(response.getStatus()).as("결제 수신 응답 코드").isEqualTo(200);
            softly.assertThat(activeConnections).as("분류를 기다리는 동안 사용 중인 DB 연결 수").hasValue(0);
        });
    }

    @Test
    @DisplayName("DB 연결을 모두 쓰고 있으면 요청이 30초가 아니라 3초쯤 기다린 뒤 실패한다")
    void failsSoonWhenEveryConnectionIsInUse() throws Exception {
        List<Connection> held = new ArrayList<>();
        try {
            for (int i = 0; i < pool.getMaximumPoolSize(); i++) {
                held.add(dataSource.getConnection());
            }

            long startedAt = System.nanoTime();
            MockHttpServletResponse login = login();
            Duration elapsed = Duration.ofNanos(System.nanoTime() - startedAt);

            assertSoftly(softly -> {
                softly.assertThat(login.getStatus()).as("로그인 응답 코드").isEqualTo(500);
                softly.assertThat(elapsed).as("걸린 시간").isBetween(Duration.ofSeconds(2), Duration.ofSeconds(6));
            });
        } finally {
            for (Connection connection : held) {
                connection.close();
            }
        }
    }

    private void subscribe(PaymentEvent event) throws Exception {
        MvcResult stream = mockMvc.perform(get("/api/payments/{eventId}/stream", event.getId())
                        .header("Authorization", testData.bearerToken(owner.getId())))
                .andExpect(request().asyncStarted())
                .andReturn();
        openStreams.put(event.getId(), stream);
    }

    private MockHttpServletResponse getPaymentFeed() throws Exception {
        return mockMvc.perform(get("/api/payments")
                        .param("month", YearMonth.now().toString())
                        .header("Authorization", testData.bearerToken(owner.getId())))
                .andReturn().getResponse();
    }

    private MockHttpServletResponse login() throws Exception {
        return mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phoneNumber\":\"01000000000\",\"password\":\"test-password\"}"))
                .andReturn().getResponse();
    }

    private int activeConnections() {
        return pool.getHikariPoolMXBean().getActiveConnections();
    }
}
