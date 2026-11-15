package com.wizlit.starter.context;

import com.wizlit.starter.constant.WizlitTraceConstants;
import io.micrometer.context.ThreadLocalAccessor;
import org.slf4j.MDC;

import java.util.HashMap;
import java.util.Map;

public class MdcThreadLocalAccessor implements ThreadLocalAccessor<Map<String, String>> {
    public static final String KEY = WizlitTraceConstants.REACTOR_CONTEXT_KEY;

    @Override
    public Object key() {
        return KEY;
    }

    @Override
    public Map<String, String> getValue() {
        Map<String, String> map = MDC.getCopyOfContextMap();
        return map != null ? new HashMap<>(map) : null;
    }

    @Override
    public void setValue(Map<String, String> value) {
        if (value != null) {
            MDC.setContextMap(new HashMap<>(value)); // Defensive Copy
        } else {
            MDC.clear();
        }
    }

    @Override
    public void setValue() {
        MDC.clear(); // Micrometer 1.1.x 표준 리셋 메서드 (reset() 대체)
    }
}
