package com.tikkle.payment;

import com.tikkle.payment.entity.PaymentEvent;
import com.tikkle.payment.entity.enums.PaymentStatus;
import com.tikkle.payment.sse.SseConnectionManager;
import com.tikkle.support.IntegrationTest;
import com.tikkle.user.entity.User;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.web.MockAsyncContext;
import org.springframework.test.web.servlet.MvcResult;

import java.io.IOException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * SSE 스트림이 정상 경로로 끝날 때 오류로 처리되지 않는지 확인합니다.
 * 2차 인증을 하러 앱을 떠나면 연결은 반드시 끊기고, 매수가 끝나면 서버가 스트림을 닫습니다.
 * 어느 쪽이든 서블릿 컨테이너는 같은 요청을 한 번 더 디스패치합니다.
 */
@ExtendWith(OutputCaptureExtension.class)
class SseStreamLifecycleTest extends IntegrationTest {

    @Autowired
    private SseConnectionManager sseConnectionManager;

    private User owner;
    private PaymentEvent event;

    @BeforeEach
    void setUp() {
        owner = testData.createUser();
        event = testData.createPaymentEvent(owner.getId(), PaymentStatus.PENDING_DEPOSIT);
    }

    @Test
    @DisplayName("매수가 끝나 서버가 스트림을 닫으면 재디스패치가 거부되지 않고 ERROR 로그가 없다")
    void serverCompletionDispatchIsNotDenied(CapturedOutput output) throws Exception {
        MvcResult stream = subscribe();

        sseConnectionManager.complete(event.getId());

        mockMvc.perform(asyncDispatch(stream)).andExpect(status().isOk());
        assertThat(errorLines(output)).isEmpty();
    }

    @Test
    @DisplayName("2차 인증을 하러 앱을 떠나 연결이 끊겨도 재디스패치가 거부되지 않고 ERROR 로그가 없다")
    void clientDisconnectIsNotAnError(CapturedOutput output) throws Exception {
        MvcResult stream = subscribe();

        // 컨테이너가 끊긴 클라이언트를 알려 주는 것과 같은 경로
        MockAsyncContext asyncContext = (MockAsyncContext) stream.getRequest().getAsyncContext();
        for (AsyncListener listener : List.copyOf(asyncContext.getListeners())) {
            listener.onError(new AsyncEvent(asyncContext, new IOException("Broken pipe")));
        }

        mockMvc.perform(asyncDispatch(stream));
        assertThat(errorLines(output)).isEmpty();
    }

    @Test
    @DisplayName("2차 인증 대기 210초가 지나 스트림이 시간 초과로 끝나도 재디스패치가 거부되지 않고 ERROR 로그가 없다")
    void streamTimeoutIsNotAnError(CapturedOutput output) throws Exception {
        MvcResult stream = subscribe();

        MockAsyncContext asyncContext = (MockAsyncContext) stream.getRequest().getAsyncContext();
        for (AsyncListener listener : List.copyOf(asyncContext.getListeners())) {
            listener.onTimeout(new AsyncEvent(asyncContext));
        }

        mockMvc.perform(asyncDispatch(stream)).andExpect(status().isOk());
        assertThat(errorLines(output)).isEmpty();
    }

    private MvcResult subscribe() throws Exception {
        return mockMvc.perform(get("/api/payments/{eventId}/stream", event.getId())
                        .header("Authorization", testData.bearerToken(owner.getId())))
                .andExpect(request().asyncStarted())
                .andReturn();
    }

    private List<String> errorLines(CapturedOutput output) {
        return output.getAll().lines()
                .filter(line -> line.contains(" ERROR "))
                .toList();
    }
}
