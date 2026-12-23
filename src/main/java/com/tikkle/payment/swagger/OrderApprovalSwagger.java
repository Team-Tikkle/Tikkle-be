package com.tikkle.payment.swagger;

import com.tikkle.global.response.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import com.tikkle.global.security.CustomUserDetails;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Tag(name = "Order Approval", description = "매수 승인/거절 API")
public interface OrderApprovalSwagger {
    @SecurityRequirement(name = "bearerAuth")
    @Operation(summary = "매수 승인", description = "대기 중인 결제 건의 매수를 승인하고 업비트에 원화 입금을 요청합니다. 요청이 접수되면 사용자에게 2차 인증이 발송되고, " +
            "인증을 마쳐 원화가 입금된 뒤에 코인을 매수합니다. 이 응답은 매수 완료가 아니라 입금 요청 접수를 뜻하므로 결과는 /stream 구독, 푸시 알림, 결제 내역 재조회로 확인합니다. " +
            "입금 요청이 실패하면 결제 건은 승인 대기로 남아 다시 승인할 수 있습니다.")
    ApiResponse<Void> approveOrder(
            @Parameter(hidden = true) @AuthenticationPrincipal CustomUserDetails userDetails,
            @Parameter(description = "승인할 결제 이벤트 ID", example = "1", required = true) Long eventId
    );

    @SecurityRequirement(name = "bearerAuth")
    @Operation(summary = "매수 진행 상황 구독 (SSE)", description = "승인한 결제 건의 진행 상황을 SSE로 받습니다. 구독하면 CONNECTED에 이어 지금 상태를 먼저 보내므로, " +
            "2차 인증을 하러 앱을 떠났다가 다시 구독해도 그 사이의 결과를 받을 수 있습니다. PROCESSING은 2차 인증 대기 중이라는 뜻이고, " +
            "SUCCESS, PENDING_TRADE, TIMEOUT, DEPOSIT_FAILED, TRADE_FAILED, UPBIT_INVALID_KEY, FAILED, CLOSED를 보낸 뒤에는 서버가 연결을 닫습니다. " +
            "210초가 지나도 연결이 닫힙니다.")
    SseEmitter streamOrderApproval(
            @Parameter(hidden = true) @AuthenticationPrincipal CustomUserDetails userDetails,
            @Parameter(description = "구독할 결제 이벤트 ID", example = "1", required = true) Long eventId
    );

    @SecurityRequirement(name = "bearerAuth")
    @Operation(summary = "매수 거절", description = "대기 중인 결제 건에 대해 매수를 거절하고 투자를 스킵합니다.")
    ApiResponse<Void> rejectOrder(
            @Parameter(hidden = true) @AuthenticationPrincipal CustomUserDetails userDetails,
            @Parameter(description = "거절할 결제 이벤트 ID", example = "1", required = true) Long eventId
    );
}