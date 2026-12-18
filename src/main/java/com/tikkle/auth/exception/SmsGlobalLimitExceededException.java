package com.tikkle.auth.exception;

import com.tikkle.global.exception.CustomException;
import com.tikkle.global.exception.ErrorCode;

public class SmsGlobalLimitExceededException extends CustomException {
    public SmsGlobalLimitExceededException() {
        super(ErrorCode.SMS_GLOBAL_LIMIT_EXCEEDED);
    }
}
