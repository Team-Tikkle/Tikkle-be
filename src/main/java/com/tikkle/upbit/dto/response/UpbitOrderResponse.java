package com.tikkle.upbit.dto.response;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

public record UpbitOrderResponse(
    String uuid,
    String side,
    @JsonProperty("ord_type") String ordType,
    String state,
    String market,
    @JsonProperty("trades") List<UpbitTrade> trades
) {
    // 더 체결될 것이 없는 주문인지. 시장가 매수는 부분 체결 뒤 남은 금액이 cancel 되는 것이 정상 흐름이라 cancel 도 포함한다
    public boolean isClosed() {
        return "done".equals(state) || "cancel".equals(state);
    }

    public record UpbitTrade(
        String market,
        String uuid,
        String price,
        String volume,
        String funds,
        String side
    ) {}
}