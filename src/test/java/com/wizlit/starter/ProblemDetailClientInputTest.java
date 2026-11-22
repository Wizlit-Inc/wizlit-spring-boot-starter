package com.wizlit.starter;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.wizlit.starter.config.WizlitStarterAutoConfiguration;
import com.wizlit.starter.constant.WizlitTraceConstants;
import com.wizlit.starter.error.ProblemDetailFactory;
import com.wizlit.starter.error.ReactiveGlobalExceptionHandler;
import com.wizlit.starter.error.ServletGlobalExceptionHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.ConversionNotSupportedException;
import org.springframework.beans.TypeMismatchException;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ReactiveWebApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.core.codec.DecodingException;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.mock.http.MockHttpInputMessage;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ServerWebInputException;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

class ProblemDetailClientInputTest {

    private static final Pattern TRACE_ID_PATTERN = Pattern.compile("^ERR-[0123456789ABCDEFGHJKMNPQRSTVWXYZ]{6}$");

    private final ProblemDetailFactory factory = new ProblemDetailFactory("test-service");
    private Logger factoryLogger;
    private ListAppender<ILoggingEvent> logAppender;

    @BeforeEach
    void setUp() {
        factoryLogger = (Logger) LoggerFactory.getLogger(ProblemDetailFactory.class);
        logAppender = new ListAppender<>();
        logAppender.start();
        factoryLogger.addAppender(logAppender);
    }

    @AfterEach
    void tearDown() {
        if (factoryLogger != null && logAppender != null) {
            factoryLogger.detachAppender(logAppender);
            logAppender.stop();
        }
        MDC.clear();
    }

    private ILoggingEvent lastLog() {
        assertThat(logAppender.list).isNotEmpty();
        return logAppender.list.get(logAppender.list.size() - 1);
    }

    private void assert4xxWarnLog(String traceId, String errorCode) {
        ILoggingEvent event = lastLog();
        assertThat(event.getLevel()).isEqualTo(Level.WARN);
        assertThat(event.getThrowableProxy()).isNull();
        assertThat(event.getMDCPropertyMap())
                .containsEntry(WizlitTraceConstants.MDC_TRACE_ID, traceId)
                .containsEntry(WizlitTraceConstants.MDC_ERROR_CODE, errorCode)
                .containsEntry(WizlitTraceConstants.MDC_HTTP_STATUS, "400")
                .doesNotContainKey(WizlitTraceConstants.MDC_ROOT_CAUSE);
    }

    private void assertErrorMdcCleared() {
        assertThat(MDC.get(WizlitTraceConstants.MDC_TRACE_ID)).isNull();
        assertThat(MDC.get(WizlitTraceConstants.MDC_ERROR_CODE)).isNull();
        assertThat(MDC.get(WizlitTraceConstants.MDC_HTTP_STATUS)).isNull();
        assertThat(MDC.get(WizlitTraceConstants.MDC_REQUEST_URI)).isNull();
        assertThat(MDC.get(WizlitTraceConstants.MDC_ROOT_CAUSE)).isNull();
        assertThat(MDC.get(WizlitTraceConstants.MDC_ERROR_LOCATION)).isNull();
    }

    @Test
    void shouldMapHttpMessageNotReadableExceptionTo400WithoutStacktrace() {
        MockHttpInputMessage body = new MockHttpInputMessage("{broken".getBytes(StandardCharsets.UTF_8));
        HttpMessageNotReadableException ex = new HttpMessageNotReadableException(
                "JSON parse error: Unexpected character '{broken' \"password\":\"secret123\"", body);

        ProblemDetail problem = factory.buildAndLog(ex, "/api/auth/google");
        String traceId = String.valueOf(problem.getProperties().get(WizlitTraceConstants.MDC_TRACE_ID));

        assertThat(problem.getStatus()).isEqualTo(400);
        assertThat(problem.getTitle()).isEqualTo("Invalid Request Body");
        assertThat(problem.getDetail()).isEqualTo("요청 본문 형식이 올바르지 않습니다.");
        assertThat(problem.getDetail()).doesNotContain("broken").doesNotContain("secret123");
        assertThat(problem.getType()).isEqualTo(URI.create("urn:wizlit:error:invalid-input"));
        assertThat(problem.getInstance()).isEqualTo(URI.create("/api/auth/google"));
        assertThat(problem.getProperties())
                .containsEntry("code", "INVALID_INPUT")
                .containsEntry("service", "test-service")
                .containsKey("timestamp");
        assertThat(traceId).matches(TRACE_ID_PATTERN);

        assert4xxWarnLog(traceId, "INVALID_INPUT");
        assertThat(lastLog().getFormattedMessage())
                .contains("[CLIENT_INPUT_ERROR]")
                .contains("exception=HttpMessageNotReadableException")
                .contains("\"password\":\"***\"")
                .doesNotContain("secret123");
        assertErrorMdcCleared();

        ServletGlobalExceptionHandler servletHandler = new ServletGlobalExceptionHandler(factory);
        MockHttpServletRequest servletReq = new MockHttpServletRequest("POST", "/api/auth/google");
        ResponseEntity<ProblemDetail> response = servletHandler.handleException(ex, servletReq);
        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(response.getHeaders().getFirst(WizlitTraceConstants.HEADER_TRACE_ID)).matches(TRACE_ID_PATTERN);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().getProperties()).containsEntry("code", "INVALID_INPUT");
    }

    @Test
    void shouldMapTypeMismatchExceptionsTo400AndPreserveConversionNotSupportedAs500() {
        TypeMismatchException plainMismatch = new TypeMismatchException("abc", Long.class);
        ProblemDetail pPlain = factory.buildAndLog(plainMismatch, "/api/path/nodes/abc");
        String plainTraceId = String.valueOf(pPlain.getProperties().get(WizlitTraceConstants.MDC_TRACE_ID));

        assertThat(pPlain.getStatus()).isEqualTo(400);
        assertThat(pPlain.getTitle()).isEqualTo("Invalid Parameter");
        assertThat(pPlain.getType()).isEqualTo(URI.create("urn:wizlit:error:invalid-params"));
        assertThat(pPlain.getProperties())
                .containsEntry("code", "INVALID_PARAMETERS")
                .doesNotContainKey("invalidParams");
        assertThat(plainTraceId).matches(TRACE_ID_PATTERN);
        assert4xxWarnLog(plainTraceId, "INVALID_PARAMETERS");

        MethodArgumentTypeMismatchException argMismatch = new MethodArgumentTypeMismatchException(
                "abc", Long.class, "userId", null, new NumberFormatException("For input string: \"abc\""));
        ProblemDetail pArg = factory.buildAndLog(argMismatch, "/api/users/abc");
        String argTraceId = String.valueOf(pArg.getProperties().get(WizlitTraceConstants.MDC_TRACE_ID));

        assertThat(pArg.getStatus()).isEqualTo(400);
        assertThat(pArg.getProperties()).containsEntry("code", "INVALID_PARAMETERS");
        @SuppressWarnings("unchecked")
        List<Map<String, String>> invalidParams = (List<Map<String, String>>) pArg.getProperties().get("invalidParams");
        assertThat(invalidParams).hasSize(1);
        assertThat(invalidParams.get(0)).containsEntry("field", "userId");
        assertThat(argTraceId).matches(TRACE_ID_PATTERN);
        assert4xxWarnLog(argTraceId, "INVALID_PARAMETERS");

        ConversionNotSupportedException serverConvErr = new ConversionNotSupportedException(
                "raw", URI.class, new IllegalStateException("No registered converter"));
        ProblemDetail p500 = factory.buildAndLog(serverConvErr, "/api/internal/convert", "ERR-CONV50");
        assertThat(p500.getStatus()).isEqualTo(500);
        assertThat(p500.getProperties()).containsEntry("code", "INTERNAL_SERVER_ERROR");
        assertThat(lastLog().getLevel()).isEqualTo(Level.ERROR);
        assertThat(lastLog().getThrowableProxy()).isNotNull();
        assertThat(lastLog().getMDCPropertyMap())
                .containsEntry(WizlitTraceConstants.MDC_HTTP_STATUS, "500")
                .containsEntry(WizlitTraceConstants.MDC_ROOT_CAUSE, IllegalStateException.class.getName());
        assertErrorMdcCleared();
    }

    @Test
    void shouldMapDecodingExceptionAndServerWebInputExceptionTo400() {
        DecodingException decodingEx = new DecodingException("JSON decoding error: Unexpected end-of-input");
        ProblemDetail problem = factory.buildAndLog(decodingEx, "/api/path/memos");
        String traceId = String.valueOf(problem.getProperties().get(WizlitTraceConstants.MDC_TRACE_ID));

        assertThat(problem.getStatus()).isEqualTo(400);
        assertThat(problem.getTitle()).isEqualTo("Invalid Request Body");
        assertThat(problem.getDetail()).isEqualTo("요청 본문 형식이 올바르지 않습니다.");
        assertThat(problem.getType()).isEqualTo(URI.create("urn:wizlit:error:invalid-input"));
        assertThat(problem.getProperties()).containsEntry("code", "INVALID_INPUT");
        assertThat(traceId).matches(TRACE_ID_PATTERN);
        assert4xxWarnLog(traceId, "INVALID_INPUT");

        ReactiveGlobalExceptionHandler reactiveHandler = new ReactiveGlobalExceptionHandler(factory);
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/api/path/memos").build());
        ResponseEntity<ProblemDetail> reactiveRes = reactiveHandler.handleException(decodingEx, exchange).block();
        assertThat(reactiveRes).isNotNull();
        assertThat(reactiveRes.getStatusCode().value()).isEqualTo(400);
        assertThat(reactiveRes.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(reactiveRes.getHeaders().getFirst(WizlitTraceConstants.HEADER_TRACE_ID)).matches(TRACE_ID_PATTERN);

        ServerWebInputException webInputEx = new ServerWebInputException("Failed to read HTTP message", null, decodingEx);
        ProblemDetail pWebInput = factory.buildAndLog(webInputEx, "/api/path/memos");
        String webInputTraceId = String.valueOf(pWebInput.getProperties().get(WizlitTraceConstants.MDC_TRACE_ID));
        assertThat(pWebInput.getStatus()).isEqualTo(400);
        assertThat(pWebInput.getProperties()).containsEntry("code", "HTTP_400");
        assertThat(webInputTraceId).matches(TRACE_ID_PATTERN);
        assert4xxWarnLog(webInputTraceId, "HTTP_400");
        assertErrorMdcCleared();
    }

    @Test
    void shouldHandleClientInputExceptionsAcrossIsolatedWebFluxAndServletClassloaders() {
        new ReactiveWebApplicationContextRunner()
                .withClassLoader(new FilteredClassLoader("jakarta.servlet", "org.springframework.web.servlet"))
                .withConfiguration(AutoConfigurations.of(WizlitStarterAutoConfiguration.class))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    ProblemDetailFactory reactiveFactory = context.getBean(ProblemDetailFactory.class);
                    ProblemDetail decoded = reactiveFactory.buildAndLog(new DecodingException("bad json"), "/api/reactive/body");
                    ProblemDetail mismatch = reactiveFactory.buildAndLog(new TypeMismatchException("x", Long.class), "/api/reactive/x");
                    assertThat(decoded.getStatus()).isEqualTo(400);
                    assertThat(mismatch.getStatus()).isEqualTo(400);
                });

        new WebApplicationContextRunner()
                .withClassLoader(new FilteredClassLoader("org.springframework.web.reactive", "reactor"))
                .withConfiguration(AutoConfigurations.of(WizlitStarterAutoConfiguration.class))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    ProblemDetailFactory servletFactory = context.getBean(ProblemDetailFactory.class);
                    MockHttpInputMessage body = new MockHttpInputMessage("{broken".getBytes(StandardCharsets.UTF_8));
                    ProblemDetail unreadable = servletFactory.buildAndLog(
                            new HttpMessageNotReadableException("malformed", body), "/api/auth/google");
                    ProblemDetail mismatch = servletFactory.buildAndLog(
                            new TypeMismatchException("x", Long.class), "/api/auth/x");
                    assertThat(unreadable.getStatus()).isEqualTo(400);
                    assertThat(mismatch.getStatus()).isEqualTo(400);
                });
    }
}
