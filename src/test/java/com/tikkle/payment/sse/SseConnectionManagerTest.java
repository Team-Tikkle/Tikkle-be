package com.tikkle.payment.sse;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

/**
 * SSE 연결 관리자가 발송 성공 여부를 어떻게 돌려주는지, 실패를 어떤 수준으로 남기는지 확인합니다.
 */
@ExtendWith(OutputCaptureExtension.class)
class SseConnectionManagerTest {

    private static final Long EVENT_ID = 1L;

    private final SseConnectionManager sseConnectionManager = new SseConnectionManager();

    @Test
    @DisplayName("연결이 없으면 발송 실패로 돌려준다")
    void returnsFalseWithoutConnection() {
        assertThat(sseConnectionManager.send(EVENT_ID, "PROCESSING", "대기 중")).isFalse();
    }

    @Test
    @DisplayName("열려 있는 연결에는 발송 성공으로 돌려준다")
    void returnsTrueForOpenConnection() {
        sseConnectionManager.createEmitter(EVENT_ID);

        assertThat(sseConnectionManager.send(EVENT_ID, "PROCESSING", "대기 중")).isTrue();
    }

    @Test
    @DisplayName("이미 닫힌 연결이 남아 있으면 예외 없이 발송 실패로 돌려주고 그 연결을 지운다")
    void returnsFalseForClosedConnectionLeftInMap() {
        // 연결이 닫히면 관리자에서 지우는 콜백이 비동기로 돌기 때문에, 닫힌 직후에는 닫힌 연결이 잠시 남는다
        SseEmitter emitter = sseConnectionManager.createEmitter(EVENT_ID);
        emitter.complete();

        assertThat(sseConnectionManager.send(EVENT_ID, "PROCESSING", "대기 중")).isFalse();

        // 지워졌으므로 새로 구독하면 다시 발송할 수 있다
        sseConnectionManager.createEmitter(EVENT_ID);
        assertThat(sseConnectionManager.send(EVENT_ID, "PROCESSING", "대기 중")).isTrue();
    }

    @Test
    @DisplayName("앱을 떠나 끊긴 연결로 보내다 실패하면 ERROR가 아니라 스택 없는 WARN 한 줄을 남긴다")
    void disconnectedSendLogsWarnWithoutStackTrace(CapturedOutput output) throws Exception {
        putEmitter(failingEmitter(new IOException("Broken pipe")));

        assertThat(sseConnectionManager.send(EVENT_ID, "PROCESSING", "대기 중")).isFalse();

        assertThat(linesWith(output, "SSE 발송 실패")).singleElement().asString()
                .contains("WARN").doesNotContain("ERROR");
        assertThat(output.getAll()).doesNotContain("at org.mockito");
    }

    @Test
    @DisplayName("예상하지 못한 발송 실패는 그대로 ERROR로 남긴다")
    void unexpectedSendFailureStillLogsError(CapturedOutput output) throws Exception {
        putEmitter(failingEmitter(new IllegalArgumentException("직렬화할 수 없는 데이터")));

        assertThat(sseConnectionManager.send(EVENT_ID, "PROCESSING", "대기 중")).isFalse();

        assertThat(linesWith(output, "SSE 발송 실패")).singleElement().asString().contains("ERROR");
    }

    private SseEmitter failingEmitter(Exception failure) throws IOException {
        SseEmitter emitter = mock(SseEmitter.class);
        doThrow(failure).when(emitter).send(any(SseEmitter.SseEventBuilder.class));
        return emitter;
    }

    @SuppressWarnings("unchecked")
    private void putEmitter(SseEmitter emitter) {
        Map<Long, SseEmitter> emitters = (Map<Long, SseEmitter>) ReflectionTestUtils.getField(sseConnectionManager, "emitters");
        emitters.put(EVENT_ID, emitter);
    }

    private List<String> linesWith(CapturedOutput output, String text) {
        return output.getAll().lines().filter(line -> line.contains(text)).toList();
    }
}
