package com.tikkle.payment.repository;

import com.tikkle.payment.entity.enums.PaymentStatus;

import java.time.LocalDateTime;

// 폴러가 한 주기에 처리할 결제 건 하나. 연동 계좌가 없으면 키가, 매수할 코인이 없으면 market 과 coinName 이 null 이다
public record PollingTarget(
        Long eventId,
        PaymentStatus status,
        Long userId,
        Integer spareChange,
        LocalDateTime createdAt,
        String depositUuid,
        LocalDateTime depositRequestedAt,
        String tradeUuid,
        LocalDateTime tradeRequestedAt,
        String market,
        String coinName,
        String encryptedAccessKey,
        String encryptedSecretKey
) {
    public boolean hasUpbitKey() {
        return encryptedAccessKey != null && encryptedSecretKey != null;
    }

    // 로그에 그대로 찍혀도 업비트 키가 (암호문이라도) 나오지 않게 한다
    @Override
    public String toString() {
        return "PollingTarget[eventId=" + eventId + ", status=" + status + ", userId=" + userId + "]";
    }
}
