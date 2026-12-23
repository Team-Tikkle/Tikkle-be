package com.tikkle.payment.service.component;

import com.tikkle.notification.entity.enums.NotificationType;
import com.tikkle.payment.entity.enums.PaymentStatus;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.Map;

/**
 * 승인한 매수가 체결되지 못하고 끝나는 경우를 모은 표입니다.
 * 원장에 남길 상태와 사유, 앱에 보낼 SSE 이벤트, 푸시 알림을 한 줄에 둡니다.
 *
 * <p>원화가 어디에 있는지 확실할 때만 위치를 알리고, 확인하지 못한 건({@link #unconfirmed})은 업비트에서 확인하도록 안내합니다.
 * SSE 이벤트의 이름과 내용은 앱과의 약속이므로 앱과 함께 바꿔야 합니다.
 */
@Getter
@RequiredArgsConstructor
public enum PurchaseEnding {
    // 입금이 이뤄지지 않은 경우. 원화가 움직이지 않았으므로 다시 승인할 수 있게 되돌린다
    DEPOSIT_TIMEOUT(PaymentStatus.PENDING_PURCHASE, "업비트 입금 2차 인증 미완료로 타임아웃(210초). PENDING_PURCHASE로 복구",
            "TIMEOUT", "업비트 2차 인증 미완료로 입금 대기 타임아웃(210초). 결제 건은 PENDING_PURCHASE로 복구되어 재승인 가능",
            NotificationType.DEPOSIT_TIMEOUT, "2차 인증 시간이 지나 투자가 승인 대기 상태로 돌아갔어요. 다시 승인해 주세요.", false),
    // 앱에는 2차 인증 시간 초과와 같은 "다시 승인할 수 있음" 화면이 필요하므로 같은 이벤트로 알린다
    DEPOSIT_CANCELLED(PaymentStatus.PENDING_PURCHASE, "업비트 입금 취소(deposit state=CANCELLED). PENDING_PURCHASE로 복구",
            "TIMEOUT", "업비트 입금이 취소됨. 결제 건은 PENDING_PURCHASE로 복구되어 재승인 가능",
            NotificationType.DEPOSIT_FAILED, "업비트 입금이 취소되어 승인 대기 상태로 돌아갔어요. 출금된 금액은 없으며 다시 승인할 수 있어요.", false),
    DEPOSIT_REJECTED(PaymentStatus.FAILED, "업비트 입금 거절(deposit state=REJECTED)",
            "DEPOSIT_FAILED", "업비트 원화 입금이 거절됨. 출금된 원화 없음",
            NotificationType.DEPOSIT_FAILED, "업비트 원화 입금이 거절되어 투자를 진행하지 못했어요. 출금된 금액은 없습니다.", false),
    // 입금이 실제로 이뤄졌다면 재승인이 이중 입금이 되므로 승인 대기로 되돌리지 않는다
    DEPOSIT_UNCONFIRMED(PaymentStatus.FAILED, "입금 상태를 확인하지 못해 종결. 2차 인증을 마쳤다면 원화가 업비트에 입금됐을 수 있음",
            "FAILED", "입금 상태를 확인하지 못해 종결. 업비트에서 입금 내역 확인 필요",
            NotificationType.DEPOSIT_FAILED, "입금 여부를 확인하지 못해 투자를 중단했어요. 2차 인증을 마쳤다면 업비트에서 입금 내역을 확인해 주세요.", true),

    // 입금은 됐지만 매수하지 못한 경우. 원화가 업비트 계좌에 남는다
    ORDER_REJECTED(PaymentStatus.FAILED, "업비트 매수 주문 접수 실패. 입금된 원화는 업비트 계좌에 잔류",
            "TRADE_FAILED", "업비트 매수 주문 접수 실패. 입금된 원화는 업비트 계좌에 잔류",
            NotificationType.TRADE_FAILED, "매수 주문이 접수되지 못했어요. 입금된 원화는 업비트 계좌에 있습니다.", false),
    // 사유의 %s 는 주문이 끝난 상태(done, cancel)다
    ORDER_NOT_FILLED(PaymentStatus.FAILED, "주문 state=%s 이나 체결 수량 0. 입금된 원화는 업비트 계좌에 잔류",
            "TRADE_FAILED", "매수가 체결되지 않았어요. 입금된 원화는 업비트 계좌에 있습니다.",
            NotificationType.TRADE_FAILED, "매수가 체결되지 않았어요. 입금된 원화는 업비트 계좌에 있습니다.", false),
    ORDER_TIMEOUT(PaymentStatus.FAILED, "매수 주문 10분 타임아웃으로 주문 취소. 입금된 원화는 업비트 계좌에 잔류",
            "TRADE_FAILED", "매수 주문 10분 타임아웃으로 취소. 입금된 원화는 업비트 계좌에 잔류",
            NotificationType.TRADE_TIMEOUT, "10분간 체결되지 않아 주문을 취소했어요. 입금된 원화는 업비트 계좌에 있습니다.", false),
    COIN_MISSING(PaymentStatus.FAILED, "targetCoin 정보 누락으로 체결 반영 불가",
            "TRADE_FAILED", "매수 처리에 실패했어요. 입금된 원화는 업비트 계좌에 있습니다.",
            NotificationType.TRADE_FAILED, "매수 처리에 실패했어요. 입금된 원화는 업비트 계좌에 있습니다.", false),

    // 코인을 샀는지 원화가 남았는지 알 수 없는 경우. 주문을 냈는지에 따라 사유만 다르다
    ORDER_UNCONFIRMED(PaymentStatus.FAILED, "매수 주문 결과를 확인하지 못해 종결. 체결됐거나 원화가 업비트 계좌에 남아 있을 수 있음",
            "FAILED", "매수 결과를 확인하지 못했어요. 업비트 앱에서 주문 내역을 확인해 주세요.",
            NotificationType.TRADE_FAILED, "매수 결과를 확인하지 못했어요. 업비트 앱에서 주문 내역을 확인해 주세요.", true),
    EXECUTION_UNCONFIRMED(PaymentStatus.FAILED, "주문 상태를 확인하지 못해 종결. 체결됐거나 미체결 주문이 남아 있을 수 있음",
            "FAILED", "매수 결과를 확인하지 못했어요. 업비트 앱에서 주문 내역을 확인해 주세요.",
            NotificationType.TRADE_FAILED, "매수 결과를 확인하지 못했어요. 업비트 앱에서 주문 내역을 확인해 주세요.", true),

    INVALID_KEY(PaymentStatus.FAILED, "업비트 API 키 만료 또는 권한 부족(401/403)",
            "UPBIT_INVALID_KEY", "업비트 API 키 만료 또는 권한 부족(401/403). 재연동 필요",
            NotificationType.UPBIT_INVALID_KEY, "투자를 계속하려면 업비트 API 키를 다시 연동해 주세요.", false);

    private final PaymentStatus status;
    private final String reason;
    private final String sseEvent;
    private final String sseMessage;
    private final NotificationType pushType;
    private final String pushBody;
    // 결과를 끝내 확인하지 못했는지. 앱의 일반 실패 화면에는 업비트에서 확인하라는 안내가 없어 푸시를 항상 보낸다
    private final boolean unconfirmed;

    /**
     * SSE 로 보낼 데이터입니다. 앱은 TIMEOUT 만 평문으로, 나머지는 JSON 으로 읽습니다.
     */
    public Object sseData() {
        return status == PaymentStatus.PENDING_PURCHASE ? sseMessage : Map.of("status", sseEvent, "message", sseMessage);
    }
}
