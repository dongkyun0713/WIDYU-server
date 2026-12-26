package com.widyu.global.config;

import java.util.Map;
import org.slf4j.MDC;
import org.springframework.core.task.TaskDecorator;

/** 작업을 맡긴 스레드의 MDC(traceId)로 실행하고, 끝나면 실행 스레드의 원래 MDC로 되돌린다(LLD-0238). */
class MdcTaskDecorator implements TaskDecorator {

    @Override
    public Runnable decorate(Runnable task) {
        Map<String, String> submitted = MDC.getCopyOfContextMap();
        return () -> {
            // 실행기가 가득 차 맡긴 스레드가 직접 실행할 수 있어 지우지 않고 되돌린다.
            Map<String, String> previous = MDC.getCopyOfContextMap();
            restore(submitted);
            try {
                task.run();
            } finally {
                restore(previous);
            }
        };
    }

    private static void restore(Map<String, String> context) {
        if (context == null) {
            MDC.clear();
            return;
        }
        MDC.setContextMap(context);
    }
}
