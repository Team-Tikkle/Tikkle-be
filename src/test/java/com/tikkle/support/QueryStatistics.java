package com.tikkle.support;

import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;

import java.util.concurrent.Callable;

/**
 * 작업 하나가 DB 에 보낸 SQL 수와 읽은 엔티티 수를 셉니다.
 */
public final class QueryStatistics {

    private QueryStatistics() {
    }

    public static Statistics of(EntityManagerFactory entityManagerFactory, Callable<?> work) throws Exception {
        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.clear();
        statistics.setStatisticsEnabled(true);
        try {
            work.call();
            return statistics;
        } finally {
            // 끄더라도 세어 둔 값은 다음 clear() 까지 남는다
            statistics.setStatisticsEnabled(false);
        }
    }
}
