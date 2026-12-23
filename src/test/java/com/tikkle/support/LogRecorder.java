package com.tikkle.support;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * 작업을 실행하는 동안 우리 코드가 남긴 INFO 이상 로그를 모읍니다.
 */
public final class LogRecorder {

    private LogRecorder() {
    }

    public static List<ILoggingEvent> logsDuring(ThrowingRunnable work) throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger("com.tikkle");
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            work.run();
        } finally {
            logger.detachAppender(appender);
        }
        return List.copyOf(appender.list).stream()
                .filter(event -> event.getLevel().isGreaterOrEqual(Level.INFO))
                .toList();
    }

    public static List<ILoggingEvent> atLevel(List<ILoggingEvent> logs, Level level) {
        return logs.stream().filter(event -> event.getLevel() == level).toList();
    }

    @FunctionalInterface
    public interface ThrowingRunnable {
        void run() throws Exception;
    }
}
