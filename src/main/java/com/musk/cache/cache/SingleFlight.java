package com.musk.cache.cache;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 并发回源合并（single-flight）。
 *
 * 问题：缓存击穿时，同一个 key 的 N 个并发请求会同时打到 DB。
 * 做法：同 key 只放行一个线程回源，其余等待结果；等待超时则自己回源兜底，避免整体被慢查询拖死。
 */
public class SingleFlight {

    private final ConcurrentHashMap<String, CompletableFuture<Object>> inFlight = new ConcurrentHashMap<>();
    private final long waitMillis;

    public SingleFlight(long waitMillis) {
        this.waitMillis = waitMillis;
    }

    @SuppressWarnings("unchecked")
    public <T> T execute(String key, Supplier<T> loader) {
        CompletableFuture<Object> mine = new CompletableFuture<>();
        CompletableFuture<Object> running = inFlight.putIfAbsent(key, mine);
        if (running != null) {
            try {
                return (T) running.get(waitMillis, TimeUnit.MILLISECONDS);
            } catch (Exception e) {
                // 合并失败不能放大成故障：降级为自己查一次
                return loader.get();
            }
        }
        try {
            T value = loader.get();
            mine.complete(value);
            return value;
        } catch (RuntimeException e) {
            mine.completeExceptionally(e);
            throw e;
        } finally {
            inFlight.remove(key, mine);
        }
    }

    public int inFlightCount() {
        return inFlight.size();
    }
}
