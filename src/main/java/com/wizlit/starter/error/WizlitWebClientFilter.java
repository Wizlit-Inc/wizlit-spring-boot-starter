package com.wizlit.starter.error;

import com.wizlit.starter.constant.WizlitTraceConstants;
import org.slf4j.MDC;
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

            // Netty 스레드 전환에 안전하도록 Reactor Context 우선 조회 후 미존재 시 ThreadLocal MDC 폴백 추출
            Map<String, String> mdc = contextView.hasKey(WizlitTraceConstants.REACTOR_CONTEXT_KEY)
                    ? contextView.get(WizlitTraceConstants.REACTOR_CONTEXT_KEY)
                    : MDC.getCopyOfContextMap();
            if (mdc != null) {
                propagateHeader(builder, request, WizlitTraceConstants.HEADER_REQUEST_ID, mdc.get(WizlitTraceConstants.MDC_REQUEST_ID), true);
                propagateHeader(builder, request, WizlitTraceConstants.HEADER_TRACE_ID, mdc.get(WizlitTraceConstants.MDC_TRACE_ID), true);
                propagateHeader(builder, request, WizlitTraceConstants.HEADER_USER_ID, mdc.get(WizlitTraceConstants.MDC_USER_ID), false);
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

    private void propagateHeader(ClientRequest.Builder builder, ClientRequest request,
                                 String headerName, String value, boolean overwrite) {
        if (value == null || value.isBlank()) {
            return;
        }
        if (overwrite) {
            builder.headers(headers -> headers.set(headerName, value));
        } else if (!request.headers().containsKey(headerName)) {
            builder.header(headerName, value);
        }
    }
}
