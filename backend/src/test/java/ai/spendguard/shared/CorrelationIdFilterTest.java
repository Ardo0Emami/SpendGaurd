package ai.spendguard.shared;

import static org.assertj.core.api.Assertions.assertThat;

import ai.spendguard.shared.web.CorrelationIdFilter;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class CorrelationIdFilterTest {

    private final CorrelationIdFilter filter = new CorrelationIdFilter();

    private String run(String incoming, AtomicReference<String> seenInMdc) throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest();
        if (incoming != null) {
            req.addHeader(CorrelationIdFilter.HEADER, incoming);
        }
        MockHttpServletResponse res = new MockHttpServletResponse();
        filter.doFilter(req, res, new MockFilterChain() {
            @Override
            public void doFilter(jakarta.servlet.ServletRequest rq, jakarta.servlet.ServletResponse rs) {
                seenInMdc.set(MDC.get(CorrelationIdFilter.MDC_KEY));
            }
        });
        assertThat(MDC.get(CorrelationIdFilter.MDC_KEY)).isNull(); // cleaned up
        return res.getHeader(CorrelationIdFilter.HEADER);
    }

    @Test
    void validIncomingIdIsKeptAndEchoed() throws Exception {
        AtomicReference<String> mdc = new AtomicReference<>();
        assertThat(run("c-123-abcdef", mdc)).isEqualTo("c-123-abcdef");
        assertThat(mdc.get()).isEqualTo("c-123-abcdef");
    }

    @Test
    void missingOrUnsafeIdIsReplacedByAGeneratedOne() throws Exception {
        for (String bad : new String[] {null, "short", "has spaces and \r\n injection", "x".repeat(65)}) {
            AtomicReference<String> mdc = new AtomicReference<>();
            String id = run(bad, mdc);
            assertThat(id).matches("[A-Za-z0-9-]{8,64}").isNotEqualTo(bad);
            assertThat(mdc.get()).isEqualTo(id);
        }
    }
}
