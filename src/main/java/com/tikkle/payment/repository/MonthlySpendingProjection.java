package com.tikkle.payment.repository;

import com.tikkle.payment.entity.enums.PaymentCategory;

/**
 * 한 달 결제를 카테고리별로 더한 값입니다. 카테고리를 정하지 못한 결제는 category 가 null 인 한 줄로 나옵니다.
 */
public interface MonthlySpendingProjection {
    PaymentCategory getCategory();
    Long getAmount();
    Long getInvestedChange();
    Long getUninvestedChange();
}
