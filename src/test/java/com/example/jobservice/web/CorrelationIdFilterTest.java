package com.example.jobservice.web;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Exercised as a unit test rather than through the API, because the interesting inputs are ones a
 * real HTTP client refuses to send: an integration test cannot put a CR/LF into a request header,
 * so it can never reach the branch this filter exists to defend.
 */
class CorrelationIdFilterTest {

    private final CorrelationIdFilter filter = new CorrelationIdFilter();

    @ParameterizedTest(name = "rejects [{0}]")
    @ValueSource(strings = {
            "evil\r\nX-Injected: attacker-controlled",  // response splitting — the reason the filter exists
            "evil\nSet-Cookie: session=stolen",
            "has spaces",
            "quote\"and<angle>",
            "",                                          // empty is not a usable id
            "0123456789012345678901234567890123456789012345678901234567890123456789"  // 70 chars, over the 64 cap
    })
    void replacesAnUnsafeCorrelationIdWithAGeneratedOne(String hostile) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(CorrelationIdFilter.HEADER, hostile);
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilterInternal(request, response, (req, res) -> { });

        String echoed = response.getHeader(CorrelationIdFilter.HEADER);
        assertThat(echoed).isNotEqualTo(hostile);
        assertThatCode(() -> UUID.fromString(echoed))
                .as("an unsafe value must be replaced by a freshly minted UUID, not sanitised in place")
                .doesNotThrowAnyException();
    }

    @Test
    void echoesACorrelationIdThatMatchesTheSafeCharset() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(CorrelationIdFilter.HEADER, "order-42_a.b");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilterInternal(request, response, (req, res) -> { });

        assertThat(response.getHeader(CorrelationIdFilter.HEADER)).isEqualTo("order-42_a.b");
    }

    @Test
    void generatesACorrelationIdWhenTheCallerSendsNone() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilterInternal(new MockHttpServletRequest(), response, (req, res) -> { });

        assertThatCode(() -> UUID.fromString(response.getHeader(CorrelationIdFilter.HEADER)))
                .doesNotThrowAnyException();
    }

    @Test
    void exposesTheIdToTheRequestThenClearsItSoPooledThreadsDoNotLeakIt() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(CorrelationIdFilter.HEADER, "during-request");
        AtomicReference<String> seenInsideChain = new AtomicReference<>();

        filter.doFilterInternal(request, new MockHttpServletResponse(),
                (req, res) -> seenInsideChain.set(MDC.get("correlationId")));

        assertThat(seenInsideChain.get()).isEqualTo("during-request");
        assertThat(MDC.get("correlationId"))
                .as("Tomcat reuses request threads; a leftover id would mislabel the next request's logs")
                .isNull();
    }
}
