package com.tikkle.global.exception;

import lombok.Getter;

@Getter
public class CustomException extends RuntimeException {
    private final ErrorCode errorCode;

    public CustomException(ErrorCode errorCode) {
        super(errorCode.getMessage());
        this.errorCode = errorCode;
    }

    /**
     * 로그에 남길 원인을 함께 담습니다. 응답에는 ErrorCode 의 메시지만 나가므로 원인은 사용자에게 보이지 않습니다.
     */
    public CustomException(ErrorCode errorCode, String detail) {
        super(errorCode.getMessage() + " (" + detail + ")");
        this.errorCode = errorCode;
    }
}