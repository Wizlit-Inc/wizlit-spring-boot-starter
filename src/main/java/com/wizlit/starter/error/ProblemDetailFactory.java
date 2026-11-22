package com.wizlit.starter.error;

import com.wizlit.starter.constant.WizlitTraceConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.ConversionNotSupportedException;
import org.springframework.beans.TypeMismatchException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.core.codec.DecodingException;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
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

    private static final String GENERIC_5XX_DETAIL = "일시적인 시스템 오류가 발생했습니다. 에러 코드를 고객센터에 전달해 주세요.";
    private static final Pattern JWT_PATTERN = Pattern.compile("eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+");
    private static final Pattern SECRET_KV_PATTERN = Pattern.compile("(?i)(\"(?:password|refreshToken|accessToken|secret)\"\\s*:\\s*\")([^\"]+)(\")");
    private static final Pattern FORMAT_PLACEHOLDER_PATTERN = Pattern.compile("%(?:\\d+\\$)?[-#+ 0,(]*\\d*(?:\\.\\d+)?[bBhHsScCdoxXeEfgGaAtT]");

    private final String serviceName;

    public ProblemDetailFactory(@Value("${spring.application.name:wizlit-unknown-service}") String serviceName) {
        this.serviceName = serviceName;
    }

    public ProblemDetail buildAndLog(Throwable ex, String requestPath) {
        return buildAndLog(ex, requestPath, null);
    }

    public ProblemDetail buildAndLog(Throwable ex, String requestPath, String headerTraceId) {
        Throwable safeEx = ex != null ? ex : new IllegalStateException("Unknown error");
        String safePath = (requestPath != null && !requestPath.isBlank()) ? requestPath : "/";
        // 1. TraceId 결정: 다운스트림 traceId -> 파라미터 헤더 traceId -> Gateway 선발급 MDC traceId -> Fall-through 신규 채번
        String previousTraceId = MDC.get(WizlitTraceConstants.MDC_TRACE_ID);
        String errorTraceId;
        if (safeEx instanceof DownstreamProblemException dpe && dpe.getExistingTraceId() != null) {
            errorTraceId = dpe.getExistingTraceId();
        } else if (headerTraceId != null && !headerTraceId.isBlank()) {
            errorTraceId = headerTraceId;
        } else if (previousTraceId != null && !previousTraceId.isBlank()) {
            errorTraceId = previousTraceId;
        } else {
            errorTraceId = ErrorTraceIdGenerator.generate();
        }

        String errorLocation = extractWizlitErrorLocation(safeEx);

        try {
            MDC.put(WizlitTraceConstants.MDC_TRACE_ID, errorTraceId);
            MDC.put(WizlitTraceConstants.MDC_REQUEST_URI, safePath);
            if (errorLocation != null) {
                MDC.put(WizlitTraceConstants.MDC_ERROR_LOCATION, errorLocation);
            }

            ProblemDetail problem;
            if (safeEx instanceof WizlitBusinessException bizEx) {
                problem = buildBusinessProblem(bizEx, errorLocation);
            } else if (safeEx instanceof BindException bindEx) {
                // MVC MethodArgumentNotValidException 및 공통 BindException (NoClassDefFoundError 방어)
                problem = buildValidationProblem(bindEx.getBindingResult(), errorLocation);
            } else if (safeEx instanceof BindingResult br) {
                // WebFlux WebExchangeBindException (implements BindingResult, 엔진 의존성 격리)
                problem = buildValidationProblem(br, errorLocation);
            } else if (safeEx instanceof HttpMessageNotReadableException || safeEx instanceof DecodingException) {
                // Spring 6 MVC HttpMessageNotReadableException 및 WebFlux/Core DecodingException (ErrorResponse 미구현 400 방어)
                problem = buildClientInputProblem(
                        safeEx, "INVALID_INPUT", "Invalid Request Body",
                        "요청 본문 형식이 올바르지 않습니다.", "urn:wizlit:error:invalid-input", null, errorLocation);
            } else if (safeEx instanceof TypeMismatchException tme && !(safeEx instanceof ConversionNotSupportedException)) {
                // Spring 6 TypeMismatchException 및 MethodArgumentTypeMismatchException (ConversionNotSupportedException 500 유지)
                String propertyName = tme.getPropertyName();
                List<Map<String, String>> invalidParams = (propertyName != null && !propertyName.isBlank())
                        ? List.of(Map.of("field", propertyName, "reason", "파라미터 형식이 올바르지 않습니다."))
                        : null;
                problem = buildClientInputProblem(
                        tme, "INVALID_PARAMETERS", "Invalid Parameter",
                        "요청 파라미터 형식이 올바르지 않습니다.", "urn:wizlit:error:invalid-params", invalidParams, errorLocation);
            } else if (safeEx instanceof DownstreamProblemException dpe) {
                problem = buildDownstreamProblem(dpe, errorLocation);
            } else if (safeEx instanceof ErrorResponse springErr) {
                problem = buildSpringErrorResponseProblem(safeEx, springErr, errorLocation);
            } else {
                problem = buildUnhandledSystemProblem(safeEx, errorLocation);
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
            // Netty 스레드 오염 방어: 로그 기록 완료 후 임시 주입된 에러 컨텍스트 100% 제거/복원
            if (previousTraceId != null) {
                MDC.put(WizlitTraceConstants.MDC_TRACE_ID, previousTraceId);
            } else {
                MDC.remove(WizlitTraceConstants.MDC_TRACE_ID);
            }
            MDC.remove(WizlitTraceConstants.MDC_ERROR_CODE);
            MDC.remove(WizlitTraceConstants.MDC_HTTP_STATUS);
            MDC.remove(WizlitTraceConstants.MDC_REQUEST_URI);
            MDC.remove(WizlitTraceConstants.MDC_ROOT_CAUSE);
            MDC.remove(WizlitTraceConstants.MDC_ERROR_LOCATION);
        }
    }

    private ProblemDetail buildBusinessProblem(WizlitBusinessException bizEx, String errorLocation) {
        WizlitErrorCode ec = bizEx.getErrorCode();
        HttpStatusCode status = ec.getStatus();
        MDC.put(WizlitTraceConstants.MDC_ERROR_CODE, ec.getCode());
        MDC.put(WizlitTraceConstants.MDC_HTTP_STATUS, String.valueOf(status.value()));

        ProblemDetail problem;
        if (status.is5xxServerError()) {
            String rootCauseClass = bindRootCause(bizEx);
            String clientDetail = resolveSafe5xxDetail(bizEx, ec);
            problem = ProblemDetail.forStatusAndDetail(status, clientDetail);
            log.error("[BIZ_5XX_ERROR] code={}, status={}, rootCause={}, location={}, detail={}",
                    ec.getCode(), status.value(), rootCauseClass, errorLocation, sanitize(bizEx.getMessage()), bizEx);
        } else {
            problem = ProblemDetail.forStatusAndDetail(status, bizEx.getMessage());
            log.warn("[BIZ_ERROR] code={}, location={}, detail={}", ec.getCode(), errorLocation, sanitize(bizEx.getMessage()));
        }
        problem.setTitle(ec.getTitle());
        problem.setType(URI.create("urn:wizlit:error:" + ec.getCode().toLowerCase().replace('_', '-')));
        problem.setProperty("code", ec.getCode());
        return problem;
    }

    private ProblemDetail buildValidationProblem(BindingResult br, String errorLocation) {
        MDC.put(WizlitTraceConstants.MDC_ERROR_CODE, "INVALID_PARAMETERS");
        MDC.put(WizlitTraceConstants.MDC_HTTP_STATUS, String.valueOf(HttpStatus.BAD_REQUEST.value()));
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "입력값 검증에 실패했습니다.");
        problem.setTitle("Validation Failed");
        problem.setType(URI.create("urn:wizlit:error:invalid-params"));
        problem.setProperty("code", "INVALID_PARAMETERS");
        problem.setProperty("invalidParams", extractBindingErrors(br));
        if (errorLocation != null) {
            log.warn("[VALIDATION_ERROR] fieldErrors={}, location={}", br.getFieldErrorCount(), errorLocation);
        } else {
            log.warn("[VALIDATION_ERROR] fieldErrors={}", br.getFieldErrorCount());
        }
        return problem;
    }

    private ProblemDetail buildClientInputProblem(
            Throwable ex,
            String errorCode,
            String title,
            String detail,
            String typeUrn,
            List<Map<String, String>> invalidParams,
            String errorLocation) {
        MDC.put(WizlitTraceConstants.MDC_ERROR_CODE, errorCode);
        MDC.put(WizlitTraceConstants.MDC_HTTP_STATUS, String.valueOf(HttpStatus.BAD_REQUEST.value()));
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, detail);
        problem.setTitle(title);
        problem.setType(URI.create(typeUrn));
        problem.setProperty("code", errorCode);
        if (invalidParams != null && !invalidParams.isEmpty()) {
            problem.setProperty("invalidParams", invalidParams);
        }
        if (errorLocation != null) {
            log.warn("[CLIENT_INPUT_ERROR] code={}, exception={}, location={}, detail={}",
                    errorCode, ex.getClass().getSimpleName(), errorLocation, sanitize(ex.getMessage()));
        } else {
            log.warn("[CLIENT_INPUT_ERROR] code={}, exception={}, detail={}",
                    errorCode, ex.getClass().getSimpleName(), sanitize(ex.getMessage()));
        }
        return problem;
    }

    private ProblemDetail buildDownstreamProblem(DownstreamProblemException dpe, String errorLocation) {
        // 연쇄 호출 이원화: 클라이언트에는 502 반환, Loki에는 발원지 원본 전량 기록
        MDC.put(WizlitTraceConstants.MDC_ERROR_CODE, "DOWNSTREAM_FAILURE");
        MDC.put(WizlitTraceConstants.MDC_HTTP_STATUS, String.valueOf(HttpStatus.BAD_GATEWAY.value()));
        String rootCauseClass = bindRootCause(dpe);

        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_GATEWAY, "연동된 내부 서비스 처리 중 오류가 발생했습니다.");
        problem.setTitle("Downstream Service Error");
        problem.setType(URI.create("urn:wizlit:error:downstream-failure"));
        problem.setProperty("code", "DOWNSTREAM_FAILURE");
        log.error("[DOWNSTREAM_ERROR] originService={}, originStatus={}, rootCause={}, location={}, originDetail={}",
                dpe.getOriginService(), dpe.getOriginStatus(), rootCauseClass, errorLocation, sanitize(dpe.getOriginDetail()), dpe);
        return problem;
    }

    private ProblemDetail buildSpringErrorResponseProblem(Throwable ex, ErrorResponse springErr, String errorLocation) {
        // Spring 6 표준 ErrorResponse 웹 예외(404 NoResourceFound, 405 MethodNotAllowed, 400 ServerWebInputException 등) 500 둔갑 방어
        HttpStatusCode status = springErr.getStatusCode();
        String errorCode = "HTTP_" + status.value();
        MDC.put(WizlitTraceConstants.MDC_ERROR_CODE, errorCode);
        MDC.put(WizlitTraceConstants.MDC_HTTP_STATUS, String.valueOf(status.value()));

        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, springErr.getBody().getDetail());
        problem.setTitle(springErr.getBody().getTitle());
        problem.setType(URI.create("urn:wizlit:error:http-" + status.value()));
        problem.setProperty("code", errorCode);
        if (status.is5xxServerError()) {
            String rootCauseClass = bindRootCause(ex);
            log.error("[SPRING_5XX_ERROR] status={}, rootCause={}, location={}, detail={}",
                    status.value(), rootCauseClass, errorLocation, sanitize(ex.getMessage()), ex);
        } else if (errorLocation != null) {
            log.warn("[SPRING_4XX_ERROR] status={}, location={}, detail={}", status.value(), errorLocation, sanitize(ex.getMessage()));
        } else {
            log.warn("[SPRING_4XX_ERROR] status={}, detail={}", status.value(), sanitize(ex.getMessage()));
        }
        return problem;
    }

    private ProblemDetail buildUnhandledSystemProblem(Throwable ex, String errorLocation) {
        // 500 보안 마스킹: 클라이언트는 고정 문구, Loki에는 rootCauseClass, errorLocation, 스택 전량 보존
        String rootCauseClass = bindRootCause(ex);
        MDC.put(WizlitTraceConstants.MDC_ERROR_CODE, "INTERNAL_SERVER_ERROR");
        MDC.put(WizlitTraceConstants.MDC_HTTP_STATUS, String.valueOf(HttpStatus.INTERNAL_SERVER_ERROR.value()));

        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, GENERIC_5XX_DETAIL);
        problem.setTitle("Internal Server Error");
        problem.setType(URI.create("urn:wizlit:error:internal-server-error"));
        problem.setProperty("code", "INTERNAL_SERVER_ERROR");
        log.error("[SYSTEM_ERROR] rootCause={}, location={}, message={}",
                rootCauseClass, errorLocation, sanitize(ex.getMessage()), ex);
        return problem;
    }

    private String bindRootCause(Throwable ex) {
        Throwable rootCause = NestedExceptionUtils.getMostSpecificCause(ex);
        String rootCauseClass = rootCause.getClass().getName();
        MDC.put(WizlitTraceConstants.MDC_ROOT_CAUSE, rootCauseClass);
        return rootCauseClass;
    }

    private String resolveSafe5xxDetail(WizlitBusinessException bizEx, WizlitErrorCode ec) {
        String defaultDetail = ec.getDefaultDetail();
        if (defaultDetail == null || defaultDetail.isBlank()) {
            return GENERIC_5XX_DETAIL;
        }
        if (FORMAT_PLACEHOLDER_PATTERN.matcher(defaultDetail).find()) {
            return GENERIC_5XX_DETAIL;
        }
        Throwable cause = bizEx.getCause();
        if (cause != null) {
            String causeMessage = cause.getMessage();
            if (causeMessage != null && !causeMessage.isBlank() && defaultDetail.contains(causeMessage)) {
                return GENERIC_5XX_DETAIL;
            }
            if (defaultDetail.contains(cause.getClass().getName())) {
                return GENERIC_5XX_DETAIL;
            }
        }
        return defaultDetail;
    }

    /**
     * AI 에이전트가 수백 줄의 프레임워크 스택트레이스를 뒤지지 않고 즉시 타깃 파일:라인을 열람할 수 있도록
     * com.wizlit.* 패키지 최상단 발원지 좌표(Class.method(File.java:Line))를 1줄로 핀셋 추출.
     * Validator / *Validator.toException 래퍼 프레임은 건너뛰어 실제 호출 서비스/매니저 프레임을 지목.
     */
    private String extractWizlitErrorLocation(Throwable ex) {
        Throwable target = NestedExceptionUtils.getMostSpecificCause(ex);
        String targetLocation = findFirstWizlitLocation(target.getStackTrace());
        if (targetLocation != null) {
            return targetLocation;
        }
        return findFirstWizlitLocation(ex.getStackTrace());
    }

    private String findFirstWizlitLocation(StackTraceElement[] stackTrace) {
        if (stackTrace == null) {
            return null;
        }
        for (StackTraceElement ste : stackTrace) {
            if (ste.getClassName().startsWith("com.wizlit.")
                    && ste.getLineNumber() > 0
                    && !isValidatorWrapperFrame(ste)) {
                return ste.getClassName() + "." + ste.getMethodName() + "(" + ste.getFileName() + ":" + ste.getLineNumber() + ")";
            }
        }
        return null;
    }

    private boolean isValidatorWrapperFrame(StackTraceElement ste) {
        String className = ste.getClassName();
        int lastDot = className.lastIndexOf('.');
        String simpleName = lastDot >= 0 ? className.substring(lastDot + 1) : className;
        int dollarIdx = simpleName.indexOf('$');
        String baseSimpleName = dollarIdx >= 0 ? simpleName.substring(0, dollarIdx) : simpleName;
        if ("Validator".equals(baseSimpleName)) {
            return true;
        }
        return baseSimpleName.endsWith("Validator") && "toException".equals(ste.getMethodName());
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
