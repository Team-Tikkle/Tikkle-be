package com.tikkle.payment.repository;

import com.tikkle.payment.entity.PaymentEvent;
import com.tikkle.payment.entity.enums.PaymentStatus;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface PaymentEventRepository extends JpaRepository<PaymentEvent, Long> {

    Optional<PaymentEvent> findByIdAndUserId(Long id, Long userId);

    // 회원 탈퇴 시 원장 일괄 삭제
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("DELETE FROM PaymentEvent p WHERE p.userId = :userId")
    void deleteAllByUserId(@Param("userId") Long userId);

    // 폴러가 한 주기에 처리할 건을 계좌·코인과 함께 한 번에 읽는다. 계좌나 코인이 없는 건도 빠지지 않는다.
    // 업비트 키는 암호문 그대로 읽는다(cast). 엔티티 필드로 읽으면 복호화할 수 없는 키 하나 때문에 목록 전체를 읽지 못한다
    @Query("SELECT new com.tikkle.payment.repository.PollingTarget(p.id, p.status, p.userId, p.spareChange, p.createdAt, " +
            "p.depositUuid, p.depositRequestedAt, p.tradeUuid, p.tradeRequestedAt, c.market, c.koreanName, " +
            "CAST(a.upbitAccessKey AS String), CAST(a.upbitSecretKey AS String)) " +
            "FROM PaymentEvent p LEFT JOIN p.targetCoin c LEFT JOIN LinkedAccount a ON a.user.id = p.userId " +
            "WHERE p.status = :status ORDER BY p.id")
    List<PollingTarget> findPollingTargets(@Param("status") PaymentStatus status);

    List<PaymentEvent> findByStatusAndCreatedAtBefore(PaymentStatus status, LocalDateTime dateTime);

    // 아래 상태 변경 쿼리는 조건에 맞을 때만 바꾸고 바뀐 행 수를 돌려준다. 읽은 뒤 다른 요청이 상태를 바꿨으면 0이다.
    // 호출한 쪽에 트랜잭션이 없으면 이 문장 하나로 커밋한다.
    // 승인 대기 건의 deposit_requested_at 은 "승인 진행 중" 표시다(업비트 입금 요청 시작 시각). staleBefore 보다 늦으면 아직 진행 중이다

    // 승인 대기 건만 미투자로 끝낸다(거절·24시간 만료). 승인이 진행 중인 건은 바꾸지 않는다
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE PaymentEvent p SET p.status = com.tikkle.payment.entity.enums.PaymentStatus.NOT_INVESTED, p.reason = :reason " +
            "WHERE p.id = :id AND p.status = com.tikkle.payment.entity.enums.PaymentStatus.PENDING_PURCHASE " +
            "AND (p.depositRequestedAt IS NULL OR p.depositRequestedAt < :staleBefore)")
    int skipIfPendingPurchase(@Param("id") Long id, @Param("reason") String reason, @Param("staleBefore") LocalDateTime staleBefore);

    // 승인 진행 중 표시를 건다. 승인 대기이고 다른 승인이 진행 중이 아닐 때만
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE PaymentEvent p SET p.depositRequestedAt = :startedAt " +
            "WHERE p.id = :id AND p.status = com.tikkle.payment.entity.enums.PaymentStatus.PENDING_PURCHASE " +
            "AND (p.depositRequestedAt IS NULL OR p.depositRequestedAt < :staleBefore)")
    int markApprovalStarted(@Param("id") Long id, @Param("startedAt") LocalDateTime startedAt, @Param("staleBefore") LocalDateTime staleBefore);

    // 입금 요청이 접수되면 입금 대기로 바꾼다. 내가 건 진행 중 표시가 그대로일 때만. 요청 시작 시각은 입금 대기 타임아웃의 기준으로 남는다
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE PaymentEvent p SET p.status = com.tikkle.payment.entity.enums.PaymentStatus.PENDING_DEPOSIT, p.depositUuid = :depositUuid " +
            "WHERE p.id = :id AND p.status = com.tikkle.payment.entity.enums.PaymentStatus.PENDING_PURCHASE AND p.depositRequestedAt = :startedAt")
    int markDepositRequested(@Param("id") Long id, @Param("startedAt") LocalDateTime startedAt, @Param("depositUuid") String depositUuid);

    // 입금 요청이 실패하면 내가 건 진행 중 표시를 지워 바로 다시 승인할 수 있게 한다
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE PaymentEvent p SET p.depositRequestedAt = NULL " +
            "WHERE p.id = :id AND p.status = com.tikkle.payment.entity.enums.PaymentStatus.PENDING_PURCHASE AND p.depositRequestedAt = :startedAt")
    int clearApprovalStarted(@Param("id") Long id, @Param("startedAt") LocalDateTime startedAt);

    long countByUserIdAndStatus(Long userId, PaymentStatus status);

    // 리스너 유실 가시화용 — 가장 최근 결제 감지 시각(월 무관), 결제가 없으면 null
    @Query("SELECT MAX(p.createdAt) FROM PaymentEvent p WHERE p.userId = :userId")
    LocalDateTime findLatestCreatedAtByUserId(@Param("userId") Long userId);

    @Query("SELECT SUM(p.amount) FROM PaymentEvent p WHERE p.userId = :userId AND p.createdAt >= :startDate AND p.createdAt <= :endDate")
    Long sumAmountByUserIdAndCreatedAtBetween(@Param("userId") Long userId, @Param("startDate") LocalDateTime startDate, @Param("endDate") LocalDateTime endDate);

    @Query("SELECT SUM(p.spareChange) FROM PaymentEvent p WHERE p.userId = :userId AND p.status IN :statuses AND p.createdAt >= :startDate AND p.createdAt <= :endDate")
    Long sumSpareChangeByUserIdAndStatusesAndCreatedAtBetween(@Param("userId") Long userId, @Param("statuses") List<PaymentStatus> statuses, @Param("startDate") LocalDateTime startDate, @Param("endDate") LocalDateTime endDate);

    @Query("SELECT p.category as category, SUM(p.amount) as amount FROM PaymentEvent p WHERE p.userId = :userId AND p.createdAt >= :startDate AND p.createdAt <= :endDate AND p.category IS NOT NULL GROUP BY p.category")
    List<CategorySpendingProjection> findCategorySpendingByUserIdAndCreatedAtBetween(@Param("userId") Long userId, @Param("startDate") LocalDateTime startDate, @Param("endDate") LocalDateTime endDate);


    @Query("SELECT p.targetCoin.market FROM PaymentEvent p WHERE p.userId = :userId AND p.status = com.tikkle.payment.entity.enums.PaymentStatus.INVESTED ORDER BY p.createdAt DESC")
    List<String> findRecentPurchasedMarkets(@Param("userId") Long userId, Pageable pageable);

    // 앱 재진입 시 진행 중인 건 복구용 — 승인 이후(입금·체결) 단계만 조회
    @EntityGraph(attributePaths = {"targetCoin"})
    @Query("SELECT p FROM PaymentEvent p " +
            "WHERE p.userId = :userId AND p.status IN :statuses " +
            "ORDER BY p.createdAt DESC, p.id DESC")
    List<PaymentEvent> findInProgress(
            @Param("userId") Long userId,
            @Param("statuses") List<PaymentStatus> statuses);

    @EntityGraph(attributePaths = {"targetCoin"})
    @Query("SELECT p FROM PaymentEvent p " +
            "WHERE p.userId = :userId " +
            "AND p.createdAt >= :startDate AND p.createdAt <= :endDate " +
            "AND p.status IN :statuses " +
            "ORDER BY p.createdAt DESC, p.id DESC")
    Slice<PaymentEvent> findHistoryFeed(
            @Param("userId") Long userId,
            @Param("startDate") LocalDateTime startDate,
            @Param("endDate") LocalDateTime endDate,
            @Param("statuses") List<PaymentStatus> statuses,
            Pageable pageable);
}