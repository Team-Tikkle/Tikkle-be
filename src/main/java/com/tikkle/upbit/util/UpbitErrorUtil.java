package com.tikkle.upbit.util;

import lombok.AccessLevel;
import lombok.NoArgsConstructor;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/**
 * 업비트 호출이 실패한 이유를 로그 한 줄에 담을 문구로 바꾸는 유틸리티 클래스입니다.
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public class UpbitErrorUtil {
    private static final int MAX_BODY_LENGTH = 200;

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

    private static String shorten(String text) {
        String line = text.replaceAll("\\s+", " ").strip();
        return line.length() <= MAX_BODY_LENGTH ? line : line.substring(0, MAX_BODY_LENGTH) + "...";
    }
}
