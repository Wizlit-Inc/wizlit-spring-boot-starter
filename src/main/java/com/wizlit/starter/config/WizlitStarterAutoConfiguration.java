package com.wizlit.starter.config;

import com.wizlit.starter.context.MdcThreadLocalAccessor;
import com.wizlit.starter.error.ProblemDetailFactory;
import com.wizlit.starter.error.ReactiveGlobalExceptionHandler;
import com.wizlit.starter.error.ServletGlobalExceptionHandler;
import com.wizlit.starter.error.WizlitWebClientFilter;
import com.wizlit.starter.filter.ReactiveMdcInboundFilter;
import com.wizlit.starter.filter.ServletMdcInboundFilter;
import io.micrometer.context.ContextRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.web.reactive.function.client.WebClientCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.reactive.function.client.ExchangeFilterFunction;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import reactor.core.publisher.Hooks;

@AutoConfiguration
public class WizlitStarterAutoConfiguration {

    @PostConstruct
    public void registerMdcContextPropagation() {
        ContextRegistry.getInstance().registerThreadLocalAccessor(new MdcThreadLocalAccessor());
    }

    @Bean
    @ConditionalOnMissingBean
    public ProblemDetailFactory problemDetailFactory(
            @Value("${spring.application.name:wizlit-unknown-service}") String serviceName) {
        return new ProblemDetailFactory(serviceName);
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.REACTIVE)
    @ConditionalOnClass({WebFilter.class, ServerWebExchange.class, Hooks.class})
    public static class ReactiveTraceConfiguration {

        @PostConstruct
        public void enableReactorContextPropagation() {
            Hooks.enableAutomaticContextPropagation();
        }

        @Bean
        @ConditionalOnMissingBean
        public ReactiveMdcInboundFilter reactiveMdcInboundFilter() {
            return new ReactiveMdcInboundFilter();
        }

        @Bean
        @ConditionalOnMissingBean
        public ReactiveGlobalExceptionHandler reactiveGlobalExceptionHandler(ProblemDetailFactory problemDetailFactory) {
            return new ReactiveGlobalExceptionHandler(problemDetailFactory);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass({ExchangeFilterFunction.class, WebClient.Builder.class, WebClientCustomizer.class})
    public static class WebClientTraceConfiguration {

        @Bean
        @ConditionalOnMissingBean
        public WizlitWebClientFilter wizlitWebClientFilter() {
            return new WizlitWebClientFilter();
        }

        @Bean
        @ConditionalOnBean(WizlitWebClientFilter.class)
        @ConditionalOnMissingBean(name = "wizlitWebClientCustomizer")
        public WebClientCustomizer wizlitWebClientCustomizer(WizlitWebClientFilter wizlitWebClientFilter) {
            return builder -> builder.filters(filters -> {
                if (filters.stream().noneMatch(f -> f instanceof WizlitWebClientFilter)) {
                    filters.add(0, wizlitWebClientFilter);
                }
            });
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    @ConditionalOnClass({OncePerRequestFilter.class, HttpServletRequest.class})
    public static class ServletTraceConfiguration {

        @Bean
        @ConditionalOnMissingBean
        public ServletMdcInboundFilter servletMdcInboundFilter() {
            return new ServletMdcInboundFilter();
        }

        @Bean
        @ConditionalOnMissingBean
        public ServletGlobalExceptionHandler servletGlobalExceptionHandler(ProblemDetailFactory problemDetailFactory) {
            return new ServletGlobalExceptionHandler(problemDetailFactory);
        }
    }
}
