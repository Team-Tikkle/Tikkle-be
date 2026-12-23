package com.tikkle.upbit.util;

import lombok.AccessLevel;
import lombok.NoArgsConstructor;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.util.StreamUtils;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * 업비트 호출이 실패한 이유를 읽어 구분하거나 로그 한 줄에 담을 문구로 바꾸는 유틸리티 클래스입니다.
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public class UpbitErrorUtil {
    private static final int MAX_BODY_LENGTH = 200;
    private static final String MARKET_OFFLINE = "market_offline";

    /**
     * 응답을 받았으면 상태 코드와 본문을, 받지 못했으면(시간 초과 등) 예외 메시지를 돌려줍니다.
     *
     * @param e 업비트 호출에서 발생한 예외
     * @return 줄바꿈이 없는 한 줄 문구
     */
    public static String describe(RestClientException e) {
        if (e instanceof RestClientResponseException response) {
            return "HTTP " + response.getStatusCode().value() + " " + shorten(response.getResponseBodyAsString());
        }
        return shorten(String.valueOf(e.getMessage()));
    }

    /**
     * 업비트 오류 응답 본문에서 오류 이름(error.name)을 꺼냅니다.
     *
     * @param body 오류 응답 본문
     * @return 오류 이름. 본문을 읽을 수 없으면 빈 문자열
     */
    public static String errorName(String body) {
        try {
            return JsonMapper.shared().readTree(body).path("error").path("name").asString("");
        } catch (JacksonException e) {
            return "";
        }
    }

    /**
     * 403 응답이 업비트 점검 때문인지 확인합니다.
     * 업비트는 키 권한이 없을 때뿐 아니라 점검 중일 때도 403으로 거절합니다. 점검이면 키에는 문제가 없으므로 재연동을 안내하면 안 됩니다.
     *
     * @param response 업비트의 403 응답
     * @return 점검 중이면 true
     */
    public static boolean isMarketOffline(ClientHttpResponse response) throws IOException {
        return MARKET_OFFLINE.equals(errorName(StreamUtils.copyToString(response.getBody(), StandardCharsets.UTF_8)));
    }

    private static String shorten(String text) {
        String line = text.replaceAll("\\s+", " ").strip();
        return line.length() <= MAX_BODY_LENGTH ? line : line.substring(0, MAX_BODY_LENGTH) + "...";
    }
}
