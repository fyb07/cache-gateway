package com.musk.cache.cache;

import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 缓存总开关。只服务于 E1 baseline：整条缓存链路旁路，直接打 DB，拿到「没有缓存」的分母。
 * 生产环境不应存在这个开关。
 */
@Component
public class CacheSwitch {

    private final AtomicBoolean enabled = new AtomicBoolean(true);

    public boolean enabled() {
        return enabled.get();
    }

    public void setEnabled(boolean value) {
        enabled.set(value);
    }
}
