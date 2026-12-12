package com.finmates.admin.files;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

class FileShareNoIndexFilterTest {

    private String robots(String uri, int status) throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", uri);
        MockHttpServletResponse res = new MockHttpServletResponse();
        new FileShareNoIndexFilter().doFilter(req, res, new MockFilterChain() {
            @Override
            public void doFilter(jakarta.servlet.ServletRequest r, jakarta.servlet.ServletResponse s) {
                ((MockHttpServletResponse) s).setStatus(status);
            }
        });
        return res.getHeader("X-Robots-Tag");
    }

    @Test
    void marksEveryShareResponseNoindex() throws Exception {
        assertThat(robots("/public/file-shares/abc", 200)).isEqualTo("noindex, nofollow");
        assertThat(robots("/public/file-shares/abc/files/3", 206)).isEqualTo("noindex, nofollow");
        assertThat(robots("/public/file-shares/abc/files/3/stream", 200)).isEqualTo("noindex, nofollow");
        assertThat(robots("/public/file-shares/nope", 404)).isEqualTo("noindex, nofollow");
        assertThat(robots("/public/file-shares/abc/unlock", 401)).isEqualTo("noindex, nofollow");
    }

    @Test
    void leavesOtherPathsAlone() throws Exception {
        assertThat(robots("/api/admin/stats", 200)).isNull();
        assertThat(robots("/actuator/health", 200)).isNull();
    }
}
