package com.tikkle.support;

import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter.DataWithMediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 보낸 이벤트를 기억하는 SSE 연결입니다. 앱이 화면을 켜 두고 결과를 기다리는 상황을 만들 때 씁니다.
 */
public class RecordingSseEmitter extends SseEmitter {

    private static final String NAME_PREFIX = "event:";

    private final List<SentEvent> sentEvents = new CopyOnWriteArrayList<>();
    private volatile boolean completed;

    /**
     * 보낸 이벤트 한 건. data 는 JSON 으로 바꾸기 전의 객체입니다.
     */
    public record SentEvent(String name, Object data) {}

    @Override
    public void send(SseEventBuilder builder) {
        // 이벤트는 "event:이름\ndata:" · 데이터 · 빈 줄의 세 조각으로 만들어진다
        List<Object> parts = builder.build().stream().map(DataWithMediaType::getData).toList();
        String header = (String) parts.get(0);
        sentEvents.add(new SentEvent(header.substring(NAME_PREFIX.length(), header.indexOf('\n')), parts.get(1)));
    }

    @Override
    public void complete() {
        completed = true;
    }

    public List<SentEvent> sentEvents() {
        return List.copyOf(sentEvents);
    }

    public boolean isCompleted() {
        return completed;
    }
}
