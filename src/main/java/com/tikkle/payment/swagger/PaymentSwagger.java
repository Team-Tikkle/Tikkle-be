package com.tikkle.payment.swagger;

import com.tikkle.global.response.ApiResponse;
import com.tikkle.payment.dto.request.PaymentScrapingRequest;
import com.tikkle.payment.dto.response.PaymentScrapingResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;

@Tag(name = "Payment", description = "결제 정보 처리 API")
public interface PaymentSwagger {
    @Operation(summary = "결제 푸시 알림 수신", description = "안드로이드 클라이언트가 스크래핑한 결제 푸시 알림 데이터를 백엔드로 전송합니다.")
    @Parameter(name = "X-Tikkle-Signature", description = "HMAC SHA256 서명값 (Body + Timestamp)", required = true, in = ParameterIn.HEADER)
    @Parameter(name = "X-Tikkle-Timestamp", description = "요청 생성 타임스탬프 (Unix Time - 초 단위)", required = true, in = ParameterIn.HEADER)
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "수신 성공. 투자할 수 있으면 PENDING_PURCHASE, 잔돈이 0원이거나 최소 투자 금액에 못 미치면 그 이유를 actionType에 담아 응답합니다. cleanMerchantName 필드는 AI 정제된 이름이 반환됩니다.",
                    content = @Content(mediaType = "application/json", examples = {
                            @ExampleObject(name = "정상 처리 (매수 대기)", value = "{ \"code\": \"SUCCESS\", \"message\": \"요청에 성공했습니다.\", \"data\": { \"paymentEventId\": 10293, \"actionType\": \"PENDING_PURCHASE\", \"cleanMerchantName\": \"스타벅스\", \"paymentAmount\": 4500, \"spareChange\": 5500, \"market\": \"KRW-BTC\", \"coinName\": \"비트코인\" } }"),
                            @ExampleObject(name = "AI 분류 실패/타임아웃 (ETC 폴백)", value = "{ \"code\": \"SUCCESS\", \"message\": \"요청에 성공했습니다.\", \"data\": { \"paymentEventId\": null, \"actionType\": \"IGNORE_NO_SPARE_CHANGE\", \"cleanMerchantName\": \"스타벅스일산문화센터\", \"paymentAmount\": 4500, \"spareChange\": 0, \"market\": null, \"coinName\": null } }")
                    })),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "잘못된 요청 (필수 값 누락, 필드 길이·형식 오류). 서명 검사를 통과한 뒤 판정합니다.",
                    content = @Content(mediaType = "application/json", examples = @ExampleObject(
                            value = "{ \"code\": \"COMMON-002\", \"message\": \"가맹점명은 100자 이하여야 합니다.\" }"
                    ))),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "보안 검증 실패 (서명 불일치 또는 타임스탬프 5분 만료)",
                    content = @Content(mediaType = "application/json", examples = @ExampleObject(
                            value = "{ \"code\": \"PAYMENT-001\", \"message\": \"유효하지 않은 서명입니다.\" }"
                    ))),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409", description = "투자 대상이 아닌 결제 (타겟 카드 불일치, 이미 처리한 결제, 잔돈 투자 꺼짐). 다시 보내도 결과가 같습니다.",
                    content = @Content(mediaType = "application/json", examples = {
                            @ExampleObject(name = "타겟 카드 불일치", value = "{ \"code\": \"PAYMENT-008\", \"message\": \"타겟 카드 결제 건이 아닙니다.\" }"),
                            @ExampleObject(name = "이미 처리한 결제", value = "{ \"code\": \"PAYMENT-009\", \"message\": \"이미 처리된 결제 요청입니다.\" }")
                    })),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "413", description = "본문 크기 초과 (8KB). 서명 검사보다 먼저 판정합니다.",
                    content = @Content(mediaType = "application/json", examples = @ExampleObject(
                            value = "{ \"code\": \"COMMON-005\", \"message\": \"업로드 가능한 파일 용량을 초과했습니다.\" }"
                    )))
    })
    ApiResponse<PaymentScrapingResponse> receivePaymentScraping(PaymentScrapingRequest request);
}