package com.musk.cache.cache;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongConsumer;

/**
 * 缓存失效广播。
 *
 * 本地缓存（L1）在多个实例之间互相不可见，只删 Redis 会导致其它实例继续返回旧值。
 * 这里用 Redis Pub/Sub 广播失效，把「不一致窗口」从 L1 的 TTL 压缩到一次网络往返。
 *
 * 已知缺陷（面试必问）：Pub/Sub 是至多一次投递，实例重启或网络抖动期间的广播会丢。
 * 兜底是 L1 的短 TTL，所以 L1 TTL 必须远小于 L2 TTL。
 */
@Component
public class InvalidationBus implements MessageListener {

    public static final String CHANNEL = "cache:invalidate";
    private static final Logger log = LoggerFactory.getLogger(InvalidationBus.class);

    private final StringRedisTemplate redis;
    private final AtomicLong received = new AtomicLong();
    private final Timer latency;
    private volatile LongConsumer localInvalidator = id -> { };

    public InvalidationBus(StringRedisTemplate redis, MeterRegistry registry) {
        this.redis = redis;
        this.latency = Timer.builder("cache.invalidation.latency")
                .description("从发布失效消息到订阅方本地失效完成的耗时")
                .publishPercentileHistogram()
                .register(registry);
    }

    public void bindLocalInvalidator(LongConsumer invalidator) {
        this.localInvalidator = invalidator;
    }

    /** 消息体带发布时刻，订阅方据此算出真实的传播延迟，而不是靠应用层估算。 */
    public void broadcast(long id) {
        redis.convertAndSend(CHANNEL, id + ":" + System.currentTimeMillis());
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        String body = new String(message.getBody(), StandardCharsets.UTF_8);
        int sep = body.indexOf(':');
        try {
            long id = Long.parseLong(sep < 0 ? body.trim() : body.substring(0, sep).trim());
            localInvalidator.accept(id);
            received.incrementAndGet();
            if (sep > 0) {
                long publishedAt = Long.parseLong(body.substring(sep + 1).trim());
                long delta = System.currentTimeMillis() - publishedAt;
                if (delta >= 0 && delta < 60_000) {
                    latency.record(delta, TimeUnit.MILLISECONDS);
                }
            }
        } catch (NumberFormatException e) {
            log.warn("忽略非法失效消息: {}", body);
        }
    }

    public long receivedCount() {
        return received.get();
    }

    public long latencyCount() {
        return latency.count();
    }

    public double latencyMeanMs() {
        return round(latency.mean(TimeUnit.MILLISECONDS));
    }

    public double latencyMaxMs() {
        return round(latency.max(TimeUnit.MILLISECONDS));
    }

    private double round(double v) {
        return Double.isNaN(v) ? 0 : Math.round(v * 100) / 100.0;
    }
}
