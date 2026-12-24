package com.zhihang.aigateway.mcp;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;

/**
 * DNS 级 SSRF（服务端请求伪造）防护守卫：
 * 1. 仅放行 http / https 协议，阻断 file://、gopher://、dict:// 等危险协议
 * 2. 将域名解析为全部真实 IP 后逐一校验（防止 DNS 指向内网或十进制/十六进制 IP 绕过）
 * 3. 拦截回环地址（127/8, ::1）、私网地址（10/8, 172.16/12, 192.168/16）、
 *    云元数据地址（169.254/16 如 169.254.169.254）、组播及未指定地址（0.0.0.0）
 * 4. 配合 WebClient 禁用 301/302 自动重定向，彻底封堵重定向跳内网攻击
 */
@Slf4j
@Component
public class SsrfGuard {

    private final boolean allowLocalhostForDev;

    public SsrfGuard(@Value("${gateway.mcp.allow-localhost-for-dev:false}") boolean allowLocalhostForDev) {
        this.allowLocalhostForDev = allowLocalhostForDev;
    }

    public void validateUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new SsrfBlockedException("endpoint URL must not be blank");
        }
        URI uri;
        try {
            uri = URI.create(rawUrl.trim());
        } catch (IllegalArgumentException e) {
            throw new SsrfBlockedException("malformed endpoint URL: " + e.getMessage());
        }

        String scheme = uri.getScheme();
        if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            throw new SsrfBlockedException("disallowed URL scheme: " + scheme);
        }

        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new SsrfBlockedException("endpoint URL missing host");
        }

        InetAddress[] resolved;
        try {
            resolved = resolveHost(host);
        } catch (UnknownHostException e) {
            throw new SsrfBlockedException("unable to resolve host: " + host);
        }

        for (InetAddress addr : resolved) {
            if (isForbiddenAddress(addr)) {
                log.warn("SSRF blocked target url={} resolvedIp={}", rawUrl, addr.getHostAddress());
                throw new SsrfBlockedException("forbidden internal or reserved IP address: " + addr.getHostAddress());
            }
        }
    }

    protected InetAddress[] resolveHost(String host) throws UnknownHostException {
        return InetAddress.getAllByName(host);
    }

    boolean isForbiddenAddress(InetAddress addr) {
        if (addr.isLoopbackAddress()) {
            return !allowLocalhostForDev;
        }
        if (addr.isAnyLocalAddress()
                || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress()
                || addr.isMulticastAddress()) {
            return true;
        }
        if (addr instanceof Inet4Address) {
            byte[] b = addr.getAddress();
            int b0 = b[0] & 0xFF;
            int b1 = b[1] & 0xFF;
            // 0.0.0.0/8
            if (b0 == 0) {
                return true;
            }
            // 100.64.0.0/10 (Carrier-Grade NAT / Alibaba Cloud internal metadata range)
            if (b0 == 100 && b1 >= 64 && b1 <= 127) {
                return true;
            }
            // 169.254.0.0/16 (AWS / GCP / Aliyun metadata endpoint 169.254.169.254)
            if (b0 == 169 && b1 == 254) {
                return true;
            }
        } else if (addr instanceof Inet6Address) {
            byte[] b = addr.getAddress();
            int b0 = b[0] & 0xFF;
            // fc00::/7 (Unique Local IPv6 Address)
            if ((b0 & 0xFE) == 0xFC) {
                return true;
            }
        }
        return false;
    }

    public static class SsrfBlockedException extends RuntimeException {
        public SsrfBlockedException(String message) {
            super(message);
        }
    }
}
