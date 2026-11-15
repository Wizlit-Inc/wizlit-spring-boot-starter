package com.wizlit.starter.error;

import com.wizlit.starter.constant.WizlitTraceConstants;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFilterFunction;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import reactor.core.publisher.Mono;

import java.util.Map;
import java.util.concurrent.TimeoutException;

public class WizlitWebClientFilter implements ExchangeFilterFunction {
    @Override
    public Mono<ClientResponse> filter(ClientRequest request, ExchangeFunction next) {
        return Mono.deferContextual(contextView -> {
            ClientRequest.Builder builder = ClientRequest.from(request);

            // Netty 스레드 전환에 안전하도록 Reactor Context에서 직접 MDC 맵 추출 (requestId, traceId, userId 동시 전파)
            if (contextView.hasKey(WizlitTraceConstants.REACTOR_CONTEXT_KEY)) {
                Map<String, String> mdc = contextView.get(WizlitTraceConstants.REACTOR_CONTEXT_KEY);
                if (mdc != null) {
                    if (mdc.containsKey(WizlitTraceConstants.MDC_REQUEST_ID)) {
                        builder.header(WizlitTraceConstants.HEADER_REQUEST_ID, mdc.get(WizlitTraceConstants.MDC_REQUEST_ID));
                    }
                    if (mdc.containsKey(WizlitTraceConstants.MDC_TRACE_ID)) {
                        builder.header(WizlitTraceConstants.HEADER_TRACE_ID, mdc.get(WizlitTraceConstants.MDC_TRACE_ID));
                    }
                    if (mdc.containsKey(WizlitTraceConstants.MDC_USER_ID) && !request.headers().containsKey(WizlitTraceConstants.HEADER_USER_ID)) {
                        builder.header(WizlitTraceConstants.HEADER_USER_ID, mdc.get(WizlitTraceConstants.MDC_USER_ID));
                    }
                }
            }

            String targetHost = request.url().getHost() != null ? request.url().getHost() : "downstream-service";

            return next.exchange(builder.build())
                .onErrorMap(
                    ex -> ex instanceof WebClientRequestException || ex instanceof TimeoutException,
                    ex -> new DownstreamProblemException(targetHost, 504, ex.getMessage(), null, ex)
                )
                .flatMap(response -> {
                    if (response.statusCode().isError()) {
                        String originTraceId = response.headers().asHttpHeaders().getFirst(WizlitTraceConstants.HEADER_TRACE_ID);
                        String serviceName = response.headers().asHttpHeaders().getFirst(WizlitTraceConstants.HEADER_SERVICE_NAME);
                        return response.bodyToMono(String.class)
                            .defaultIfEmpty("")
                            .flatMap(body -> Mono.error(new DownstreamProblemException(
                                serviceName != null ? serviceName : targetHost,
                                response.statusCode().value(),
                                body,
                                originTraceId,
                                null
                            )));
                    }
                    return Mono.just(response);
                });
        });
    }
}
