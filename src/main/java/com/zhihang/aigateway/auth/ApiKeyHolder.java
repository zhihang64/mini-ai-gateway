package com.zhihang.aigateway.auth;

/**
 * 线程级虚拟 Key 上下文，必须在拦截器 afterCompletion 中清理以防内存泄漏与串租户。
 */
public final class ApiKeyHolder {

    private static final ThreadLocal<ApiKeyContext> CONTEXT = new ThreadLocal<>();

    private ApiKeyHolder() {
    }

    public static void set(ApiKeyContext context) {
        CONTEXT.set(context);
    }

    public static ApiKeyContext get() {
        return CONTEXT.get();
    }

    public static void clear() {
        CONTEXT.remove();
    }
}
