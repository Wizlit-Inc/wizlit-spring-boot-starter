package com.wizlit.starter.error;

import com.wizlit.starter.constant.WizlitTraceConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.validation.BindException;
import org.springframework.validation.BindingResult;
import org.springframework.web.ErrorResponse;
import org.springframework.web.util.UriUtils;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

public class ProblemDetailFactory {
    private static final Logger log = LoggerFactory.getLogger(ProblemDetailFactory.class);

    private static final Pattern JWT_PATTERN = Pattern.compile("eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+");
    private static final Pattern SECRET_KV_PATTERN = Pattern.compile("(?i)(\"(?:password|refreshToken|accessToken|secret)\"\\s*:\\s*\")([^\"]+)(\")");

    private final String serviceName;

    public ProblemDetailFactory(@Value("${spring.application.name:wizlit-unknown-service}") String serviceName) {
        this.serviceName = serviceName;
    }

    public ProblemDetail buildAndLog(Throwable ex, String requestPath) {
        return buildAndLog(ex, requestPath, null);
    }

    public ProblemDetail buildAndLog(Throwable ex, String requestPath, String headerTraceId) {
        String safePath = (requestPath != null && !requestPath.isBlank()) ? requestPath : "/";
        // 1. TraceId 결정: 다운스트림 traceId -> 파라미터 헤더 traceId -> Gateway 선발급 MDC traceId -> Fall-through 신규 채번
        String mdcTraceId = MDC.get(WizlitTraceConstants.MDC_TRACE_ID);
        String errorTraceId;
        if (ex instanceof DownstreamProblemException dpe && dpe.getExistingTraceId() != null) {
            errorTraceId = dpe.getExistingTraceId();
        } else if (headerTraceId != null && !headerTraceId.isBlank()) {
            errorTraceId = headerTraceId;
        } else if (mdcTraceId != null && !mdcTraceId.isBlank()) {
            errorTraceId = mdcTraceId;
        } else {
            errorTraceId = ErrorTraceIdGenerator.generate();
        }

        MDC.put(WizlitTraceConstants.MDC_ERROR_CODE, errorTraceId);
        MDC.put(WizlitTraceConstants.MDC_REQUEST_URI, safePath);
        String errorLocation = extractWizlitErrorLocation(ex);
        if (errorLocation != null) {
            MDC.put(WizlitTraceConstants.MDC_ERROR_LOCATION, errorLocation);
        }

        try {
            ProblemDetail problem;
            if (ex instanceof WizlitBusinessException bizEx) {
                WizlitErrorCode ec = bizEx.getErrorCode();
                problem = ProblemDetail.forStatusAndDetail(ec.getStatus(), bizEx.getMessage());
                problem.setTitle(ec.getTitle());
                problem.setType(URI.create("urn:wizlit:error:" + ec.getCode().toLowerCase().replace('_', '-')));
                problem.setProperty("code", ec.getCode());
                log.warn("[BIZ_ERROR] code={}, location={}, detail={}", ec.getCode(), errorLocation, sanitize(bizEx.getMessage()));
            } else if (ex instanceof BindException bindEx) {
                // MVC MethodArgumentNotValidException 및 공통 BindException (NoClassDefFoundError 방어)
                problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "입력값 검증에 실패했습니다.");
                problem.setTitle("Validation Failed");
                problem.setType(URI.create("urn:wizlit:error:invalid-params"));
                problem.setProperty("code", "INVALID_PARAMETERS");
                problem.setProperty("invalidParams", extractBindingErrors(bindEx.getBindingResult()));
                log.warn("[VALIDATION_ERROR] fieldErrors={}", bindEx.getFieldErrorCount());
            } else if (ex instanceof BindingResult br) {
                // WebFlux WebExchangeBindException (implements BindingResult, 엔진 의존성 격리)
                problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "입력값 검증에 실패했습니다.");
                problem.setTitle("Validation Failed");
                problem.setType(URI.create("urn:wizlit:error:invalid-params"));
                problem.setProperty("code", "INVALID_PARAMETERS");
                problem.setProperty("invalidParams", extractBindingErrors(br));
                log.warn("[VALIDATION_ERROR] fieldErrors={}", br.getFieldErrorCount());
            } else if (ex instanceof DownstreamProblemException dpe) {
                // 연쇄 호출 이원화: 클라이언트에는 502 반환, Loki에는 발원지 원본 전량 기록
                problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_GATEWAY, "연동된 내부 서비스 처리 중 오류가 발생했습니다.");
                problem.setTitle("Downstream Service Error");
                problem.setType(URI.create("urn:wizlit:error:downstream-failure"));
                problem.setProperty("code", "DOWNSTREAM_FAILURE");
                log.error("[DOWNSTREAM_ERROR] originService={}, originStatus={}, location={}, originDetail={}",
                        dpe.getOriginService(), dpe.getOriginStatus(), errorLocation, sanitize(dpe.getOriginDetail()), dpe);
            } else if (ex instanceof ErrorResponse springErr) {
                // Spring 6 표준 웹 예외(404 NoResourceFound, 405 MethodNotAllowed, 400 HttpMessageNotReadable 등) 500 둔갑 방어
                HttpStatusCode status = springErr.getStatusCode();
                problem = ProblemDetail.forStatusAndDetail(status, springErr.getBody().getDetail());
                problem.setTitle(springErr.getBody().getTitle());
                problem.setType(URI.create("urn:wizlit:error:http-" + status.value()));
                problem.setProperty("code", "HTTP_" + status.value());
                if (status.is5xxServerError()) {
                    log.error("[SPRING_5XX_ERROR] status={}, location={}, detail={}", status.value(), errorLocation, sanitize(ex.getMessage()), ex);
                } else {
                    log.warn("[SPRING_4XX_ERROR] status={}, detail={}", status.value(), sanitize(ex.getMessage()));
                }
            } else {
                // 500 보안 마스킹: 클라이언트는 고정 문구, Loki에는 rootCauseClass, errorLocation, 스택 전량 보존
                Throwable rootCause = NestedExceptionUtils.getMostSpecificCause(ex);
                String rootCauseClass = rootCause.getClass().getName();
                MDC.put(WizlitTraceConstants.MDC_ROOT_CAUSE, rootCauseClass);

                problem = ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR,
                        "일시적인 시스템 오류가 발생했습니다. 에러 코드를 고객센터에 전달해 주세요.");
                problem.setTitle("Internal Server Error");
                problem.setType(URI.create("urn:wizlit:error:internal-server-error"));
                problem.setProperty("code", "INTERNAL_SERVER_ERROR");
                log.error("[SYSTEM_ERROR] rootCause={}, location={}, message={}",
                        rootCauseClass, errorLocation, sanitize(ex.getMessage()), ex);
            }

            // 2차 예외 및 이중 인코딩 방어: URI 파싱 시도 후 실패 시에만 UriUtils 인코딩 적용
            try {
                problem.setInstance(URI.create(safePath));
            } catch (Exception parseEx) {
                problem.setInstance(URI.create(UriUtils.encodePath(safePath, StandardCharsets.UTF_8)));
            }

            problem.setProperty(WizlitTraceConstants.MDC_TRACE_ID, errorTraceId);
            problem.setProperty("service", serviceName);
            problem.setProperty("timestamp", OffsetDateTime.now().toString());

            return problem;
        } finally {
            // Netty 스레드 오염 방어: 로그 기록 완료 후 임시 주입된 에러 컨텍스트 100% 제거
            MDC.remove(WizlitTraceConstants.MDC_ERROR_CODE);
            MDC.remove(WizlitTraceConstants.MDC_REQUEST_URI);
            MDC.remove(WizlitTraceConstants.MDC_ROOT_CAUSE);
            MDC.remove(WizlitTraceConstants.MDC_ERROR_LOCATION);
        }
    }

    /**
     * AI 에이전트가 수백 줄의 프레임워크 스택트레이스를 뒤지지 않고 즉시 타깃 파일:라인을 열람할 수 있도록
     * com.wizlit.* 패키지 최상단 발원지 좌표(Class.method(File.java:Line))를 1줄로 핀셋 추출.
     */
    private String extractWizlitErrorLocation(Throwable ex) {
        Throwable target = NestedExceptionUtils.getMostSpecificCause(ex);
        for (StackTraceElement ste : target.getStackTrace()) {
            if (ste.getClassName().startsWith("com.wizlit.") && ste.getLineNumber() > 0) {
                return ste.getClassName() + "." + ste.getMethodName() + "(" + ste.getFileName() + ":" + ste.getLineNumber() + ")";
            }
        }
        for (StackTraceElement ste : ex.getStackTrace()) {
            if (ste.getClassName().startsWith("com.wizlit.") && ste.getLineNumber() > 0) {
                return ste.getClassName() + "." + ste.getMethodName() + "(" + ste.getFileName() + ":" + ste.getLineNumber() + ")";
            }
        }
        return null;
    }

    private List<Map<String, String>> extractBindingErrors(BindingResult br) {
        return br.getFieldErrors().stream()
                .map(fe -> Map.of("field", fe.getField(), "reason", fe.getDefaultMessage() != null ? fe.getDefaultMessage() : "Invalid value"))
                .toList();
    }

    private String sanitize(String raw) {
        if (raw == null) return "";
        String truncated = raw.length() > 4096 ? raw.substring(0, 4096) + "...(truncated)" : raw;
        String maskedJwt = JWT_PATTERN.matcher(truncated).replaceAll("***MASKED_JWT***");
        return SECRET_KV_PATTERN.matcher(maskedJwt).replaceAll("$1***$3");
    }
}
