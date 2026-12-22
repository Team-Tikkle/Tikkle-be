package com.tikkle.support;

import com.tikkle.global.security.jwt.JwtProvider;
import com.tikkle.investment.entity.AiRecommendationHistory;
import com.tikkle.investment.entity.Coin;
import com.tikkle.investment.entity.InvestmentProfile;
import com.tikkle.investment.entity.enums.CryptoTheme;
import com.tikkle.investment.entity.enums.DiversificationType;
import com.tikkle.investment.entity.enums.MemeAcceptance;
import com.tikkle.investment.entity.enums.RiskTolerance;
import com.tikkle.investment.entity.enums.TrendSensitivity;
import com.tikkle.investment.repository.AiRecommendationHistoryRepository;
import com.tikkle.investment.repository.CoinRepository;
import com.tikkle.investment.repository.InvestmentProfileRepository;
import com.tikkle.payment.entity.PaymentCategoryMapping;
import com.tikkle.payment.entity.PaymentEvent;
import com.tikkle.payment.entity.enums.PaymentCategory;
import com.tikkle.payment.entity.enums.PaymentStatus;
import com.tikkle.payment.entity.enums.RuleType;
import com.tikkle.payment.repository.PaymentCategoryMappingRepository;
import com.tikkle.payment.repository.PaymentEventRepository;
import com.tikkle.settings.entity.CategorySpareChangeRule;
import com.tikkle.settings.repository.CategorySpareChangeRuleRepository;
import com.tikkle.user.entity.LinkedAccount;
import com.tikkle.user.entity.User;
import com.tikkle.user.entity.enums.TwoFactorProvider;
import com.tikkle.user.repository.LinkedAccountRepository;
import com.tikkle.user.repository.UserRepository;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 테스트에 필요한 사용자·연동 계정·잔돈 규칙·분류 사전·코인·결제 이벤트를 만들어 저장하고, 인증 헤더를 발급합니다.
 * 값은 전부 테스트용 가짜 값입니다.
 */
@TestComponent
public class TestDataFactory {

    public static final String UPBIT_ACCESS_KEY = "test-only-upbit-access-key";
    public static final String UPBIT_SECRET_KEY = "test-only-upbit-secret-key-0123456789";

    private final UserRepository userRepository;
    private final LinkedAccountRepository linkedAccountRepository;
    private final PaymentEventRepository paymentEventRepository;
    private final CoinRepository coinRepository;
    private final CategorySpareChangeRuleRepository categorySpareChangeRuleRepository;
    private final PaymentCategoryMappingRepository paymentCategoryMappingRepository;
    private final InvestmentProfileRepository investmentProfileRepository;
    private final AiRecommendationHistoryRepository aiRecommendationHistoryRepository;
    private final JwtProvider jwtProvider;

    // 전화번호는 UNIQUE 라서 테스트마다 겹치지 않게 번호를 올린다
    private final AtomicInteger sequence = new AtomicInteger();

    public TestDataFactory(UserRepository userRepository,
                           LinkedAccountRepository linkedAccountRepository,
                           PaymentEventRepository paymentEventRepository,
                           CoinRepository coinRepository,
                           CategorySpareChangeRuleRepository categorySpareChangeRuleRepository,
                           PaymentCategoryMappingRepository paymentCategoryMappingRepository,
                           InvestmentProfileRepository investmentProfileRepository,
                           AiRecommendationHistoryRepository aiRecommendationHistoryRepository,
                           JwtProvider jwtProvider) {
        this.userRepository = userRepository;
        this.linkedAccountRepository = linkedAccountRepository;
        this.paymentEventRepository = paymentEventRepository;
        this.coinRepository = coinRepository;
        this.categorySpareChangeRuleRepository = categorySpareChangeRuleRepository;
        this.paymentCategoryMappingRepository = paymentCategoryMappingRepository;
        this.investmentProfileRepository = investmentProfileRepository;
        this.aiRecommendationHistoryRepository = aiRecommendationHistoryRepository;
        this.jwtProvider = jwtProvider;
    }

    public User createUser() {
        int number = sequence.incrementAndGet();
        return userRepository.save(User.builder()
                .name("테스트" + number)
                .phoneNumber(String.format("010%08d", number))
                .password("encoded-password")
                .build());
    }

    /**
     * 업비트 키와 대상 카드가 등록된 연동 계정을 만듭니다. 2차 인증 수단은 null 을 줄 수 있습니다.
     */
    public LinkedAccount createLinkedAccount(User user, TwoFactorProvider twoFactorProvider) {
        return linkedAccountRepository.save(LinkedAccount.builder()
                .user(user)
                .upbitAccessKey(UPBIT_ACCESS_KEY)
                .upbitSecretKey(UPBIT_SECRET_KEY)
                .targetCardCompany("KBANK")
                .targetCardLast4("1234")
                .twoFactorProvider(twoFactorProvider)
                .build());
    }

    /**
     * 사용자가 한 카테고리에 설정한 잔돈 규칙을 만듭니다.
     */
    public CategorySpareChangeRule createSpareChangeRule(User user, PaymentCategory category, RuleType ruleType) {
        return categorySpareChangeRuleRepository.save(CategorySpareChangeRule.builder()
                .user(user)
                .category(category)
                .ruleType(ruleType)
                .build());
    }

    /**
     * 가맹점 이름에 이 키워드가 들어 있으면 주어진 카테고리로 분류되도록 분류 사전에 한 줄을 넣습니다.
     * 사전에 있는 가맹점은 AI 분류를 거치지 않습니다.
     */
    public PaymentCategoryMapping createCategoryMapping(String keyword, PaymentCategory category) {
        return paymentCategoryMappingRepository.save(PaymentCategoryMapping.builder()
                .keyword(keyword)
                .category(category)
                .build());
    }

    /**
     * 중립적인 성향(HOLD, PARTIAL_TREND)에 관심 테마만 다른 투자 성향을 만듭니다.
     */
    public InvestmentProfile createInvestmentProfile(User user, CryptoTheme... themes) {
        return investmentProfileRepository.save(InvestmentProfile.builder()
                .user(user)
                .riskTolerance(RiskTolerance.HOLD)
                .trendSensitivity(TrendSensitivity.PARTIAL_TREND)
                .cryptoThemes(Set.of(themes))
                .diversificationType(DiversificationType.BALANCED)
                .memeAcceptance(MemeAcceptance.NONE)
                .build());
    }

    /**
     * AI 가 만든 추천 후보군의 DB 이력을 만듭니다. 성향 키는 {@link #createInvestmentProfile} 의 성향과 같습니다.
     */
    public AiRecommendationHistory createCandidateHistory(String candidatesJson) {
        return aiRecommendationHistoryRepository.save(AiRecommendationHistory.builder()
                .profileHashKey(RiskTolerance.HOLD.name() + ":" + TrendSensitivity.PARTIAL_TREND.name())
                .fngIndex("50")
                .btcDominance("50")
                .weeklyTrend("0")
                .candidatesJson(candidatesJson)
                .build());
    }

    /**
     * 잔돈 5,500원이 계산된 결제 이벤트를 주어진 상태로 만듭니다.
     */
    public PaymentEvent createPaymentEvent(Long userId, PaymentStatus status) {
        return paymentEventRepository.save(PaymentEvent.builder()
                .userId(userId)
                .cardCompany("KBANK")
                .cardNumberLast4("1234")
                .merchant("스타벅스")
                .rawMerchant("스타벅스 강남점")
                .amount(4500)
                .spareChange(5500)
                .category(PaymentCategory.CAFE)
                .transactionId("tx-" + UUID.randomUUID())
                .status(status)
                .build());
    }

    public Coin createCoin(String market, String koreanName) {
        return coinRepository.save(Coin.builder()
                .market(market)
                .koreanName(koreanName)
                .englishName(market)
                .build());
    }

    /**
     * 승인돼 업비트 원화 입금(2차 인증)을 기다리는 결제 이벤트를 만듭니다.
     * 입금 요청 시각은 지금으로부터 elapsed 만큼 전으로 맞춥니다.
     */
    public PaymentEvent createPendingDepositEvent(Long userId, Coin targetCoin, String depositUuid, Duration elapsed) {
        PaymentEvent event = approvablePaymentEvent(userId, targetCoin);
        event.updateToPendingDeposit(depositUuid);
        // 요청 시각을 바꾸는 메서드가 엔티티에 없어 필드에 직접 넣는다
        ReflectionTestUtils.setField(event, "depositRequestedAt", LocalDateTime.now().minus(elapsed));
        return paymentEventRepository.save(event);
    }

    /**
     * 매수 주문이 접수돼 체결을 기다리는 결제 이벤트를 만듭니다.
     * 주문 접수 시각은 지금으로부터 elapsed 만큼 전으로 맞춥니다.
     */
    public PaymentEvent createPendingTradeEvent(Long userId, Coin targetCoin, String tradeUuid, Duration elapsed) {
        PaymentEvent event = approvablePaymentEvent(userId, targetCoin);
        event.updateToPendingTrade(tradeUuid);
        // 접수 시각을 바꾸는 메서드가 엔티티에 없어 필드에 직접 넣는다
        ReflectionTestUtils.setField(event, "tradeRequestedAt", LocalDateTime.now().minus(elapsed));
        return paymentEventRepository.save(event);
    }

    private PaymentEvent approvablePaymentEvent(Long userId, Coin targetCoin) {
        return PaymentEvent.builder()
                .userId(userId)
                .cardCompany("KBANK")
                .cardNumberLast4("1234")
                .merchant("스타벅스")
                .rawMerchant("스타벅스 강남점")
                .amount(4500)
                .spareChange(5500)
                .category(PaymentCategory.CAFE)
                .transactionId("tx-" + UUID.randomUUID())
                .status(PaymentStatus.PENDING_PURCHASE)
                .targetCoin(targetCoin)
                .build();
    }

    public String bearerToken(Long userId) {
        return "Bearer " + jwtProvider.createAccessToken(userId);
    }
}
