package com.tikkle.user.repository;

import com.tikkle.user.entity.LinkedAccount;
import com.tikkle.user.entity.enums.TwoFactorProvider;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

@Repository
public interface LinkedAccountRepository extends JpaRepository<LinkedAccount, Long> {
    Optional<LinkedAccount> findByUserId(Long userId);
    boolean existsByUserId(Long userId);
    void deleteByUserId(Long userId);

    // 키와 2차 인증 수단만 바꾼다. 엔티티를 읽어 두었다가 저장하면 그 사이에 바뀐 다른 컬럼까지 되돌린다. 키는 컨버터를 거쳐 암호화된다
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE LinkedAccount a SET a.upbitAccessKey = :accessKey, a.upbitSecretKey = :secretKey, " +
            "a.twoFactorProvider = :twoFactorProvider WHERE a.user.id = :userId")
    int updateUpbitCredentials(@Param("userId") Long userId,
                               @Param("accessKey") String accessKey,
                               @Param("secretKey") String secretKey,
                               @Param("twoFactorProvider") TwoFactorProvider twoFactorProvider);
}