package com.wizlit.starter.error;

import com.wizlit.starter.constant.WizlitTraceConstants;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.Map;

@RestControllerAdvice
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.REACTIVE)
public class ReactiveGlobalExceptionHandler {
    private final ProblemDetailFactory problemDetailFactory;

    public ReactiveGlobalExceptionHandler(ProblemDetailFactory problemDetailFactory) {
        this.problemDetailFactory = problemDetailFactory;
    }

    @ExceptionHandler(Throwable.class)
    public Mono<ResponseEntity<ProblemDetail>> handleException(Throwable ex, ServerWebExchange exchange) {
        return Mono.deferContextual(contextView -> {
            String requestPath = exchange.getRequest().getPath().value();
            String headerTraceId = exchange.getRequest().getHeaders().getFirst(WizlitTraceConstants.HEADER_TRACE_ID);
            if ((headerTraceId == null || headerTraceId.isBlank()) && contextView.hasKey(WizlitTraceConstants.REACTOR_CONTEXT_KEY)) {
                Map<String, String> mdc = contextView.get(WizlitTraceConstants.REACTOR_CONTEXT_KEY);
                if (mdc != null) {
                    headerTraceId = mdc.get(WizlitTraceConstants.MDC_TRACE_ID);
                }
            }
            ProblemDetail problem = problemDetailFactory.buildAndLog(ex, requestPath, headerTraceId);
            Object traceIdObj = problem.getProperties() != null ? problem.getProperties().get(WizlitTraceConstants.MDC_TRACE_ID) : null;
            ResponseEntity.BodyBuilder builder = ResponseEntity.status(problem.getStatus())
                    .contentType(MediaType.APPLICATION_PROBLEM_JSON);
            if (traceIdObj != null) {
                builder.header(WizlitTraceConstants.HEADER_TRACE_ID, traceIdObj.toString());
            }
            return Mono.just(builder.body(problem));
        });
    }
}
