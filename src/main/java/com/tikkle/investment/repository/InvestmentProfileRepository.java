package com.tikkle.investment.repository;

import com.tikkle.investment.entity.InvestmentProfile;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface InvestmentProfileRepository extends JpaRepository<InvestmentProfile, Long> {
    // 결제의 코인 추천과 설정 조회 응답은 트랜잭션이 끝난 뒤에 관심 테마를 읽으므로 성향과 함께 가져온다
    @EntityGraph(attributePaths = "cryptoThemes")
    Optional<InvestmentProfile> findByUserId(Long userId);
}