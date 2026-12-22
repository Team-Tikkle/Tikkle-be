package com.tikkle.settings.service;

import com.tikkle.settings.entity.CategorySpareChangeRule;
import com.tikkle.settings.repository.CategorySpareChangeRuleRepository;
import com.tikkle.user.repository.LinkedAccountRepository;
import com.tikkle.user.exception.LinkedAccountNotFoundException;
import com.tikkle.user.exception.NoCategoryRuleException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Redis에서 사용자 설정을 조회하고, 캐시 미스나 Redis 장애 시 DB에서 읽는 서비스입니다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SettingsCacheService {
    private final LinkedAccountRepository linkedAccountRepository;
    private final CategorySpareChangeRuleRepository categorySpareChangeRuleRepository;
    private final RedisTemplate<String, String> redisTemplate;

    /**
     * Redis에서 유저 설정을 조회하고, 캐시 미스 시 DB에서 복구한다.
     * Redis가 응답하지 않으면 DB 값을 그대로 돌려준다.
     */
    public Map<String, String> getUserSettings(Long userId) {
        String redisKey = SettingsCacheManager.USER_SETTINGS_CACHE_PREFIX + userId;
        Map<Object, Object> rawSettings;
        try {
            rawSettings = redisTemplate.opsForHash().entries(redisKey);
        } catch (DataAccessException e) {
            // 응답하지 않는 Redis에 다시 쓰면 같은 장애를 한 번 더 기다리게 되므로 캐시는 채우지 않는다
            log.warn("[SettingsCacheService] 설정 캐시 조회 실패 (DB 조회로 대체) - userId: {}, reason: {}", userId, e.getMessage());
            return loadSettingsFromDb(userId);
        }

        if (rawSettings != null && !rawSettings.isEmpty()) {
            Map<String, String> settings = new HashMap<>();
            rawSettings.forEach((k, v) -> settings.put(String.valueOf(k), String.valueOf(v)));
            return settings;
        }

        log.warn("[SettingsCacheService] Redis 캐시 미스 발생 (DB 복구 진행) - userId: {}", userId);

        Map<String, String> settings = loadSettingsFromDb(userId);
        cacheSettings(redisKey, userId, settings);
        return settings;
    }

    private Map<String, String> loadSettingsFromDb(Long userId) {
        var accountOpt = linkedAccountRepository.findByUserId(userId);
        if (accountOpt.isEmpty()) {
            log.error("[SettingsCacheService] 연동 계좌(카드) 정보 미존재 - userId: {}", userId);
            throw new LinkedAccountNotFoundException();
        }

        var account = accountOpt.get();
        List<CategorySpareChangeRule> rules = categorySpareChangeRuleRepository.findByUserId(userId);
        if (rules == null || rules.isEmpty()) {
            log.error("[SettingsCacheService] 카테고리 잔돈 규칙 미존재 - userId: {}", userId);
            throw new NoCategoryRuleException();
        }

        Map<String, String> settings = new HashMap<>();
        // 타겟 카드 미등록 상태면 필드를 넣지 않는다(결제 시 타겟 카드 불일치로 처리됨)
        if (account.getTargetCardCompany() != null) {
            settings.put("targetCardCompany", account.getTargetCardCompany());
        }
        if (account.getTargetCardLast4() != null) {
            settings.put("targetCardLast4", account.getTargetCardLast4());
        }
        settings.put("isInvestmentEnabled", String.valueOf(account.isInvestmentEnabled()));
        rules.forEach(rule -> {
            if (rule.getCategory() != null) {
                settings.put(rule.getCategory().name(), rule.getRuleType().name());
            }
        });

        return settings;
    }

    private void cacheSettings(String redisKey, Long userId, Map<String, String> settings) {
        try {
            redisTemplate.opsForHash().putAll(redisKey, settings);
        } catch (DataAccessException e) {
            log.warn("[SettingsCacheService] 설정 캐시 저장 실패 - userId: {}, reason: {}", userId, e.getMessage());
        }
    }
}