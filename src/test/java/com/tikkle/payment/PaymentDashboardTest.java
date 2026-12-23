package com.tikkle.payment;

import com.tikkle.payment.dto.response.PaymentDashboardResponse;
import com.tikkle.payment.dto.response.PaymentDashboardResponse.CategorySpending;
import com.tikkle.payment.entity.PaymentEvent;
import com.tikkle.payment.entity.enums.PaymentCategory;
import com.tikkle.payment.entity.enums.PaymentStatus;
import com.tikkle.payment.repository.PaymentEventRepository;
import com.tikkle.payment.service.PaymentHistoryService;
import com.tikkle.support.IntegrationTest;
import com.tikkle.support.QueryStatistics;
import com.tikkle.user.entity.User;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 결제 대시보드가 이 달의 합계와 승인 대기 건수, 마지막 결제 시각을 맞게 집계하는지 확인합니다.
 */
class PaymentDashboardTest extends IntegrationTest {

    private static final String MONTH = "2026-11";
    private static final LocalDateTime IN_MONTH = LocalDateTime.of(2026, 11, 15, 12, 0);
    private static final LocalDateTime BEFORE_MONTH = LocalDateTime.of(2026, 10, 31, 23, 59, 59, 999_999_000);
    private static final LocalDateTime AFTER_MONTH = LocalDateTime.of(2026, 12, 3, 9, 30);

    @Autowired
    private PaymentHistoryService paymentHistoryService;

    @Autowired
    private PaymentEventRepository paymentEventRepository;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private User owner;

    @BeforeEach
    void setUp() {
        owner = testData.createUser();
    }

    @Test
    @DisplayName("이 달 결제만 상태와 카테고리에 맞게 더한다")
    void sumsPaymentsOfTheMonth() {
        savePayment(owner, PaymentStatus.INVESTED, PaymentCategory.CAFE, 4_500, 500, LocalDateTime.of(2026, 11, 1, 0, 0));
        savePayment(owner, PaymentStatus.INVESTED, PaymentCategory.FOOD, 12_300, 700, IN_MONTH);
        savePayment(owner, PaymentStatus.NOT_INVESTED, PaymentCategory.FOOD, 8_100, 900, IN_MONTH);
        savePayment(owner, PaymentStatus.FAILED, PaymentCategory.CAFE, 3_800, 200, IN_MONTH);
        savePayment(owner, PaymentStatus.PENDING_PURCHASE, PaymentCategory.MART, 30_000, 1_000, IN_MONTH);
        savePayment(owner, PaymentStatus.PENDING_DEPOSIT, PaymentCategory.MART, 1_000, 100, IN_MONTH);
        savePayment(owner, PaymentStatus.PENDING_TRADE, PaymentCategory.TRAFFIC, 1_500, 300,
                LocalDateTime.of(2026, 11, 30, 23, 59, 59, 999_999_000));
        // 카테고리를 정하지 못한 결제는 총 결제 금액과 잔돈에는 들어가고 카테고리 목록에는 나오지 않는다
        savePayment(owner, PaymentStatus.INVESTED, null, 7_000, 3_000, IN_MONTH);
        // 앞뒤 달과 다른 사용자의 결제는 더하지 않는다
        savePayment(owner, PaymentStatus.INVESTED, PaymentCategory.CAFE, 100_000, 10_000, BEFORE_MONTH);
        savePayment(owner, PaymentStatus.PENDING_PURCHASE, PaymentCategory.CAFE, 200_000, 20_000, AFTER_MONTH);
        savePayment(testData.createUser(), PaymentStatus.INVESTED, PaymentCategory.CAFE, 400_000, 40_000, IN_MONTH);

        PaymentDashboardResponse dashboard = paymentHistoryService.getDashboard(owner.getId(), MONTH);

        assertSoftly(softly -> {
            softly.assertThat(dashboard.totalPayment()).as("총 결제 금액").isEqualTo(68_200);
            softly.assertThat(dashboard.totalInvestedChange()).as("투자된 잔돈").isEqualTo(4_200);
            softly.assertThat(dashboard.totalUninvested()).as("투자되지 않은 잔돈").isEqualTo(1_100);
            softly.assertThat(dashboard.pendingCount()).as("승인 대기 건수(모든 달)").isEqualTo(2);
            softly.assertThat(dashboard.lastPaymentDetectedAt()).as("마지막 결제 시각(모든 달)").isEqualTo(AFTER_MONTH);
            softly.assertThat(dashboard.categorySpending()).as("카테고리별 소비(금액이 큰 순)").containsExactly(
                    new CategorySpending("MART", 31_000),
                    new CategorySpending("FOOD", 20_400),
                    new CategorySpending("CAFE", 8_300),
                    new CategorySpending("TRAFFIC", 1_500));
        });
    }

    @Test
    @DisplayName("이 달 결제가 없으면 합계는 0이고, 승인 대기 건수와 마지막 결제 시각은 다른 달의 것을 보여 준다")
    void returnsZeroForMonthWithoutPayments() {
        savePayment(owner, PaymentStatus.PENDING_PURCHASE, PaymentCategory.CAFE, 4_500, 500, BEFORE_MONTH);

        PaymentDashboardResponse dashboard = paymentHistoryService.getDashboard(owner.getId(), MONTH);

        assertThat(dashboard).isEqualTo(new PaymentDashboardResponse(0, 0, 0, 1, BEFORE_MONTH, List.of()));
    }

    @Test
    @DisplayName("결제가 하나도 없으면 마지막 결제 시각은 비어 있다")
    void returnsEmptyDashboardWithoutAnyPayment() {
        PaymentDashboardResponse dashboard = paymentHistoryService.getDashboard(owner.getId(), MONTH);

        assertThat(dashboard).isEqualTo(new PaymentDashboardResponse(0, 0, 0, 0, null, List.of()));
    }

    @Test
    @DisplayName("금액이 같은 카테고리는 이름순으로 돌려준다")
    void ordersCategoriesOfSameAmountByName() {
        savePayment(owner, PaymentStatus.INVESTED, PaymentCategory.SHOPPING, 5_000, 500, IN_MONTH);
        savePayment(owner, PaymentStatus.INVESTED, PaymentCategory.TRAFFIC, 9_000, 500, IN_MONTH);
        savePayment(owner, PaymentStatus.INVESTED, PaymentCategory.CAFE, 5_000, 500, IN_MONTH);

        assertThat(paymentHistoryService.getDashboard(owner.getId(), MONTH).categorySpending())
                .extracting(CategorySpending::category).containsExactly("TRAFFIC", "CAFE", "SHOPPING");
    }

    @Test
    @DisplayName("다음 달 1일 0시 정각의 결제는 대시보드와 결제 내역에서 다음 달에만 나온다")
    void countsMidnightPaymentOnlyInNextMonth() {
        savePayment(owner, PaymentStatus.INVESTED, PaymentCategory.CAFE, 4_500, 500, LocalDateTime.of(2026, 12, 1, 0, 0));

        assertSoftly(softly -> {
            softly.assertThat(paymentHistoryService.getDashboard(owner.getId(), "2026-11").totalPayment()).as("11월 대시보드").isZero();
            softly.assertThat(historyCount("2026-11")).as("11월 결제 내역").isZero();
            softly.assertThat(paymentHistoryService.getDashboard(owner.getId(), "2026-12").totalPayment()).as("12월 대시보드").isEqualTo(4_500);
            softly.assertThat(historyCount("2026-12")).as("12월 결제 내역").isEqualTo(1);
        });
    }

    @Test
    @DisplayName("대시보드 요청 하나에 SQL을 네 번만 보낸다")
    void readsDashboardWithFourQueries() throws Exception {
        savePayment(owner, PaymentStatus.INVESTED, PaymentCategory.CAFE, 4_500, 500, IN_MONTH);

        Statistics statistics = QueryStatistics.of(entityManagerFactory, () -> mockMvc.perform(get("/api/payments/dashboard")
                        .param("month", MONTH)
                        .header("Authorization", testData.bearerToken(owner.getId())))
                .andExpect(status().isOk()));

        assertThat(statistics.getPrepareStatementCount())
                .as("인증이 읽는 사용자 1 + 월 집계 1 + 승인 대기 건수 1 + 마지막 결제 시각 1").isEqualTo(4);
    }

    private int historyCount(String month) {
        return paymentHistoryService.getHistoryFeed(owner.getId(), "ALL", month, PageRequest.of(0, 10)).getNumberOfElements();
    }

    private void savePayment(User user, PaymentStatus status, PaymentCategory category, int amount, int spareChange, LocalDateTime createdAt) {
        PaymentEvent event = paymentEventRepository.save(PaymentEvent.builder()
                .userId(user.getId())
                .cardCompany("KBANK")
                .cardNumberLast4("1234")
                .merchant("가맹점")
                .rawMerchant("가맹점")
                .amount(amount)
                .spareChange(spareChange)
                .category(category)
                .transactionId("tx-" + UUID.randomUUID())
                .status(status)
                .build());
        // 생성 시각은 저장할 때 현재 시각으로 채워지므로 저장한 뒤에 바꾼다
        jdbcTemplate.update("UPDATE payment_events SET created_at = ? WHERE id = ?", createdAt, event.getId());
    }
}
