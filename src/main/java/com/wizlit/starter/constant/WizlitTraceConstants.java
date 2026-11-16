package com.wizlit.starter.constant;

public final class WizlitTraceConstants {
    private WizlitTraceConstants() {}

    // 1. HTTP & Kafka Header Keys (Gateway <-> Microservices <-> Kafka Functionals)
    public static final String HEADER_REQUEST_ID = "X-Wizlit-Request-Id";
    public static final String HEADER_TRACE_ID = "X-Trace-Id";
    public static final String HEADER_USER_ID = "X-User-Id";
    public static final String HEADER_USER_ROLES = "X-User-Roles";
    public static final String HEADER_SERVICE_NAME = "X-Service-Name";
    public static final String HEADER_CONTRACT_ID = "X-Contract-Id";

    // 2. MDC & Reactor Context Map Keys (AI 1초 역추적 & 자율 디버깅 표준 키)
    public static final String REACTOR_CONTEXT_KEY = "wizlit.mdc";
    public static final String MDC_REQUEST_ID = "requestId";
    public static final String MDC_TRACE_ID = "traceId";
    public static final String MDC_USER_ID = "userId";
    public static final String MDC_CONTRACT_ID = "contractId";
    public static final String MDC_REQUEST_URI = "requestUri";
    public static final String MDC_ERROR_CODE = "errorCode";
    public static final String MDC_HTTP_STATUS = "httpStatus";
    public static final String MDC_ROOT_CAUSE = "rootCauseClass";
    public static final String MDC_ERROR_LOCATION = "errorLocation";
}
