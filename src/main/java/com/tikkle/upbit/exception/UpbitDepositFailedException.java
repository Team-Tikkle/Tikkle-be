package com.tikkle.upbit.exception;

import com.tikkle.global.exception.CustomException;
import com.tikkle.global.exception.ErrorCode;

public class UpbitDepositFailedException extends CustomException {
    public UpbitDepositFailedException(String detail) {
        super(ErrorCode.UPBIT_DEPOSIT_FAILED, detail);
    }
}