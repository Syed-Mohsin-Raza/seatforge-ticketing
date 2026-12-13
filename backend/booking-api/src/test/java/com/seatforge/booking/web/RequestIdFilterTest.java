package com.seatforge.booking.web;

import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class RequestIdFilterTest {

    private final RequestIdFilter filter = new RequestIdFilter();

    private String run(MockHttpServletRequest request, MockHttpServletResponse response) throws Exception {
        AtomicReference<String> seenInChain = new AtomicReference<>();
        filter.doFilter(request, response, (req, res) -> seenInChain.set(MDC.get("requestId")));
        assertThat(MDC.get("requestId")).as("the logging context is cleaned up").isNull();
        return seenInChain.get();
    }

    @Test
    void generatesAnIdWhenNoneIsSent() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        String seen = run(new MockHttpServletRequest(), response);

        assertThat(seen).isNotBlank();
        assertThat(response.getHeader("X-Request-Id")).isEqualTo(seen);
    }

    @Test
    void keepsAWellFormedIncomingId() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("X-Request-Id", "demo-123");
        MockHttpServletResponse response = new MockHttpServletResponse();

        String seen = run(request, response);

        assertThat(seen).isEqualTo("demo-123");
        assertThat(response.getHeader("X-Request-Id")).isEqualTo("demo-123");
    }

    @Test
    void replacesAnUnsafeIncomingId() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("X-Request-Id", "bad id with spaces\nInjected: header");
        MockHttpServletResponse response = new MockHttpServletResponse();

        String seen = run(request, response);

        assertThat(seen).doesNotContain(" ").doesNotContain("\n").hasSize(36);
    }
}