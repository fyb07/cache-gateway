package com.musk.cache.cache;

import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * L2（Redis）可用性开关。
 * 只服务于一件事：故障注入实验。把它置为 down 后，所有 Redis 读写被跳过，
 * 用来验证「Redis 整体不可用时，系统降级到 DB 而不是整体 500」。
 */
@Component
public class RedisGate {

    private final AtomicBoolean down = new AtomicBoolean(false);

    public boolean available() {
        return !down.get();
    }

    public void setDown(boolean value) {
        down.set(value);
    }

    public boolean isDown() {
        return down.get();
    }
}
