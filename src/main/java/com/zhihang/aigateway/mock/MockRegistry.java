package com.zhihang.aigateway.mock;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 内存中的 Mock 通道注册表，支持运行时修改参数做故障注入。
 */
@Component
public class MockRegistry {

    private final Map<String, MockChannelProfile> profiles = new ConcurrentHashMap<>();

    public MockRegistry() {
        reset();
    }

    public final void reset() {
        profiles.clear();
        profiles.put("primary", new MockChannelProfile());
        profiles.put("backup", new MockChannelProfile());
    }

    public MockChannelProfile get(String channel) {
        MockChannelProfile profile = profiles.get(channel);
        if (profile == null) {
            throw new IllegalArgumentException("unknown mock channel: " + channel);
        }
        return profile.copy();
    }

    public MockChannelProfile update(String channel, MockChannelProfile profile) {
        if (!profiles.containsKey(channel)) {
            throw new IllegalArgumentException("unknown mock channel: " + channel);
        }
        profiles.put(channel, profile.copy());
        return profile.copy();
    }

    public Map<String, MockChannelProfile> all() {
        Map<String, MockChannelProfile> snapshot = new TreeMap<>();
        profiles.forEach((k, v) -> snapshot.put(k, v.copy()));
        return snapshot;
    }
}
