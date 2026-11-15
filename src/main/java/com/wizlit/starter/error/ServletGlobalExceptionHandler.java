package com.wizlit.starter.error;

import com.wizlit.starter.constant.WizlitTraceConstants;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class ServletGlobalExceptionHandler {
    private final ProblemDetailFactory problemDetailFactory;

    public ServletGlobalExceptionHandler(ProblemDetailFactory problemDetailFactory) {
        this.problemDetailFactory = problemDetailFactory;
    }

    @ExceptionHandler(Throwable.class)
    public ResponseEntity<ProblemDetail> handleException(Throwable ex, HttpServletRequest request) {
        String requestPath = request.getRequestURI();
        String headerTraceId = request.getHeader(WizlitTraceConstants.HEADER_TRACE_ID);
        ProblemDetail problem = problemDetailFactory.buildAndLog(ex, requestPath, headerTraceId);
        Object traceIdObj = problem.getProperties() != null ? problem.getProperties().get(WizlitTraceConstants.MDC_TRACE_ID) : null;
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(problem.getStatus())
                .contentType(MediaType.APPLICATION_PROBLEM_JSON);
        if (traceIdObj != null) {
            builder.header(WizlitTraceConstants.HEADER_TRACE_ID, traceIdObj.toString());
        }
        return builder.body(problem);
    }
}
