package com.tikkle.upbit.exception;

import com.tikkle.global.exception.CustomException;
import com.tikkle.global.exception.ErrorCode;

public class UpbitOrderUnconfirmedException extends CustomException {
    public UpbitOrderUnconfirmedException(String detail) {
        super(ErrorCode.UPBIT_ORDER_UNCONFIRMED, detail);
    }
}
