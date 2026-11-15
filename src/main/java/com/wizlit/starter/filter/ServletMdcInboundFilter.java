package com.wizlit.starter.filter;

import com.wizlit.starter.constant.WizlitTraceConstants;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class ServletMdcInboundFilter extends OncePerRequestFilter {
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        String requestId = request.getHeader(WizlitTraceConstants.HEADER_REQUEST_ID);
        String finalReqId = (requestId != null && !requestId.isBlank()) ? requestId : UUID.randomUUID().toString();
        String traceId = request.getHeader(WizlitTraceConstants.HEADER_TRACE_ID);
        String userId = request.getHeader(WizlitTraceConstants.HEADER_USER_ID);
        String contractId = request.getHeader(WizlitTraceConstants.HEADER_CONTRACT_ID);

        try {
            MDC.put(WizlitTraceConstants.MDC_REQUEST_ID, finalReqId);
            if (traceId != null && !traceId.isBlank()) MDC.put(WizlitTraceConstants.MDC_TRACE_ID, traceId);
            if (userId != null) MDC.put(WizlitTraceConstants.MDC_USER_ID, userId);
            if (contractId != null && !contractId.isBlank()) MDC.put(WizlitTraceConstants.MDC_CONTRACT_ID, contractId);

            filterChain.doFilter(request, response);
        } finally {
            MDC.remove(WizlitTraceConstants.MDC_REQUEST_ID);
            MDC.remove(WizlitTraceConstants.MDC_TRACE_ID);
            MDC.remove(WizlitTraceConstants.MDC_USER_ID);
            MDC.remove(WizlitTraceConstants.MDC_CONTRACT_ID);
        }
    }
}
