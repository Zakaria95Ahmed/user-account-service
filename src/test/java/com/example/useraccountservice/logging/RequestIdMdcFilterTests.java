package com.example.useraccountservice.logging;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RequestIdMdcFilterTests {

    private final RequestIdMdcFilter filter = new RequestIdMdcFilter();

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    private String runChain(String headerValue, MockHttpServletResponse response) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/anything");
        if (headerValue != null) {
            request.addHeader("X-Request-Id", headerValue);
        }
        AtomicReference<String> seen = new AtomicReference<>();
        FilterChain chain = (req, res) -> seen.set(MDC.get("requestId"));
        filter.doFilter(request, response, chain);
        return seen.get();
    }

    @Test
    void validIncomingRequestIdIsInTheMdcDuringTheChainAndRemovedAfterwards() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        String seen = runChain("abc-123", response);
        assertThat(seen).isEqualTo("abc-123");
        assertThat(response.getHeader("X-Request-Id")).isEqualTo("abc-123");
        assertThat(MDC.get("requestId")).isNull();
    }

    @Test
    void missingRequestIdGetsAGeneratedUuid() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        String seen = runChain(null, response);
        assertThat(seen).isNotNull();
        assertThat(UUID.fromString(seen).toString()).isEqualTo(seen);
        assertThat(response.getHeader("X-Request-Id")).isEqualTo(seen);
    }

    @Test
    void oversizedRequestIdIsReplacedByAGeneratedUuid() throws Exception {
        String tooLong = "a".repeat(129);
        MockHttpServletResponse response = new MockHttpServletResponse();
        String seen = runChain(tooLong, response);
        assertThat(seen).isNotEqualTo(tooLong);
        assertThat(UUID.fromString(seen).toString()).isEqualTo(seen);
    }

    @Test
    void requestIdWithLineBreaksIsReplacedByAGeneratedUuid() throws Exception {
        String evil = "abc\r\nSet-Cookie: x=1";
        MockHttpServletResponse response = new MockHttpServletResponse();
        String seen = runChain(evil, response);
        assertThat(seen).isNotEqualTo(evil);
        assertThat(UUID.fromString(seen).toString()).isEqualTo(seen);
        assertThat(response.getHeader("X-Request-Id")).isEqualTo(seen);
    }

    @Test
    void mdcIsClearedEvenWhenTheChainThrows() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/anything");
        request.addHeader("X-Request-Id", "will-be-cleared");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = (req, res) -> {
            throw new ServletException("boom");
        };
        assertThatThrownBy(() -> filter.doFilter(request, response, chain)).isInstanceOf(ServletException.class);
        assertThat(MDC.get("requestId")).isNull();
    }
}