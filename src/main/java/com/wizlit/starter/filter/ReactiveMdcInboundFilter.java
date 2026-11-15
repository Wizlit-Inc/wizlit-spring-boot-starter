package com.wizlit.starter.filter;

import com.wizlit.starter.constant.WizlitTraceConstants;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.REACTIVE)
public class ReactiveMdcInboundFilter implements WebFilter {
    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String requestId = exchange.getRequest().getHeaders().getFirst(WizlitTraceConstants.HEADER_REQUEST_ID);
        String finalReqId = (requestId != null && !requestId.isBlank()) ? requestId : UUID.randomUUID().toString();
        String traceId = exchange.getRequest().getHeaders().getFirst(WizlitTraceConstants.HEADER_TRACE_ID);
        String userId = exchange.getRequest().getHeaders().getFirst(WizlitTraceConstants.HEADER_USER_ID);
        String contractId = exchange.getRequest().getHeaders().getFirst(WizlitTraceConstants.HEADER_CONTRACT_ID);

        Map<String, String> mdcMap = new HashMap<>();
        mdcMap.put(WizlitTraceConstants.MDC_REQUEST_ID, finalReqId);
        if (traceId != null && !traceId.isBlank()) mdcMap.put(WizlitTraceConstants.MDC_TRACE_ID, traceId);
        if (userId != null) mdcMap.put(WizlitTraceConstants.MDC_USER_ID, userId);
        if (contractId != null && !contractId.isBlank()) mdcMap.put(WizlitTraceConstants.MDC_CONTRACT_ID, contractId);

        return chain.filter(exchange)
                .contextWrite(context -> context.put(WizlitTraceConstants.REACTOR_CONTEXT_KEY, mdcMap));
    }
}
