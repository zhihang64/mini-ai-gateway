package com.zhihang.aigateway.mcp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SsrfGuardTest {

    private final SsrfGuard strictGuard = new SsrfGuard(false);

    @ParameterizedTest
    @ValueSource(strings = {
            "http://127.0.0.1:8080/admin",
            "http://127.0.0.2/secret",
            "http://10.0.0.1/internal",
            "http://172.16.0.5/api",
            "http://192.168.1.10/router",
            "http://169.254.169.254/latest/meta-data/",
            "http://100.100.100.200/latest/meta-data/",
            "http://0.0.0.0:9080/",
            "http://[::1]:8080/internal",
            "file:///etc/passwd",
            "gopher://127.0.0.1:6379/_INFO",
            "ftp://example.com/file"
    })
    void blocksInternalCloudMetadataAndDangerousSchemes(String url) {
        assertThatThrownBy(() -> strictGuard.validateUrl(url))
                .isInstanceOf(SsrfGuard.SsrfBlockedException.class);
    }

    @Test
    void allowsPublicRoutableIpOverHttps() {
        assertThatCode(() -> strictGuard.validateUrl("https://93.184.216.34/mcp/tools"))
                .doesNotThrowAnyException();
    }

    @Test
    void allowsLoopbackOnlyWhenDevModeExplicitlyEnabled() {
        SsrfGuard devGuard = new SsrfGuard(true);
        assertThatCode(() -> devGuard.validateUrl("http://127.0.0.1:8000/mcp/kb_search"))
                .doesNotThrowAnyException();
        // Even in dev mode, cloud metadata endpoint MUST stay blocked!
        assertThatThrownBy(() -> devGuard.validateUrl("http://169.254.169.254/latest/meta-data/"))
                .isInstanceOf(SsrfGuard.SsrfBlockedException.class);
    }
}
