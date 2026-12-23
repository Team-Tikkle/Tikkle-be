package com.tikkle.payment.scheduler;

import com.tikkle.payment.entity.enums.PaymentStatus;
import com.tikkle.payment.repository.PaymentEventRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 입금·체결 폴러가 한 바퀴를 끝낼 때마다 하트비트에 기록하는지 확인합니다.
 * 원장을 읽지 못해 한 바퀴를 끝내지 못하면 기록하지 않아야 경보가 그 상황을 잡습니다.
 */
class PollingSchedulerHeartbeatTest {

    private final PaymentEventRepository repository = mock(PaymentEventRepository.class);
    private final PollerHeartbeat heartbeat = mock(PollerHeartbeat.class);

    @Test
    @DisplayName("입금 폴러는 한 바퀴를 끝내면 하트비트에 기록한다")
    void depositPollerRecordsHeartbeat() {
        given(repository.findPollingTargets(PaymentStatus.PENDING_DEPOSIT)).willReturn(List.of());
        UpbitDepositPollingScheduler scheduler =
                new UpbitDepositPollingScheduler(repository, mock(UpbitDepositPollingProcessor.class), heartbeat);

        scheduler.pollDepositStatus();

        verify(heartbeat).recordDepositPoll();
    }

    @Test
    @DisplayName("입금 폴러가 원장을 읽지 못하면 하트비트에 기록하지 않는다")
    void depositPollerDoesNotRecordWhenLedgerReadFails() {
        given(repository.findPollingTargets(PaymentStatus.PENDING_DEPOSIT)).willThrow(new IllegalStateException("DB 끊김"));
        UpbitDepositPollingScheduler scheduler =
                new UpbitDepositPollingScheduler(repository, mock(UpbitDepositPollingProcessor.class), heartbeat);

        assertThatThrownBy(scheduler::pollDepositStatus).isInstanceOf(IllegalStateException.class);
        verify(heartbeat, never()).recordDepositPoll();
    }

    @Test
    @DisplayName("체결 폴러는 한 바퀴를 끝내면 하트비트에 기록한다")
    void tradePollerRecordsHeartbeat() {
        given(repository.findPollingTargets(PaymentStatus.PENDING_TRADE)).willReturn(List.of());
        UpbitTradePollingScheduler scheduler =
                new UpbitTradePollingScheduler(repository, mock(UpbitTradePollingProcessor.class), heartbeat);

        scheduler.pollTradeStatus();

        verify(heartbeat).recordTradePoll();
    }

    @Test
    @DisplayName("체결 폴러가 원장을 읽지 못하면 하트비트에 기록하지 않는다")
    void tradePollerDoesNotRecordWhenLedgerReadFails() {
        given(repository.findPollingTargets(PaymentStatus.PENDING_TRADE)).willThrow(new IllegalStateException("DB 끊김"));
        UpbitTradePollingScheduler scheduler =
                new UpbitTradePollingScheduler(repository, mock(UpbitTradePollingProcessor.class), heartbeat);

        assertThatThrownBy(scheduler::pollTradeStatus).isInstanceOf(IllegalStateException.class);
        verify(heartbeat, never()).recordTradePoll();
    }
}
