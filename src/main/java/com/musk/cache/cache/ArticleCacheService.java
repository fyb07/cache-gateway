package com.musk.cache.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.musk.cache.model.Article;
import com.musk.cache.repo.ArticleRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 三级读路径：L1 Caffeine → L2 Redis → DB（并发合并）。
 * 写路径：更新 DB → 删 Redis → 广播失效本地 → 其它实例 L1 失效。
 *
 * 设计取舍：
 * 1) 先更库后删缓存（Cache-Aside）。反过来「先删缓存再更库」在并发下更容易读到旧值回填。
 * 2) 删缓存而不是更新缓存。更新缓存会引入并发写覆盖，且写多读少时白算。
 * 3) L1 TTL(10s) 远小于 L2 TTL(300s)。因为广播可能丢，TTL 是最后一道兜底。
 */
@Service
public class ArticleCacheService {

    private static final Logger log = LoggerFactory.getLogger(ArticleCacheService.class);
    private static final String NULL_SENTINEL = "__NULL__";
    private static final Duration L2_TTL = Duration.ofSeconds(300);
    private static final Duration L2_NULL_TTL = Duration.ofSeconds(60);
    private static final Duration L1_TTL = Duration.ofSeconds(10);

    private final ArticleRepository repo;
    private final StringRedisTemplate redis;
    private final InvalidationBus bus;
    private final RedisGate gate;
    private final CacheSwitch cacheSwitch;
    private final ObjectMapper mapper = new ObjectMapper();
    private final SingleFlight singleFlight = new SingleFlight(200);
    private final boolean singleFlightEnabled;

    private final Cache<Long, Optional<Article>> l1 = Caffeine.newBuilder()
            .maximumSize(20_000)
            .expireAfterWrite(L1_TTL)
            .recordStats()
            .build();

    private final Counter l1Hit;
    private final Counter l2Hit;
    private final Counter dbLoad;
    private final Counter degraded;

    public ArticleCacheService(ArticleRepository repo,
                               StringRedisTemplate redis,
                               InvalidationBus bus,
                               RedisGate gate,
                               CacheSwitch cacheSwitch,
                               MeterRegistry registry,
                               @Value("${cache.singleflight.enabled:true}") boolean singleFlightEnabled) {
        this.repo = repo;
        this.redis = redis;
        this.bus = bus;
        this.gate = gate;
        this.cacheSwitch = cacheSwitch;
        this.singleFlightEnabled = singleFlightEnabled;
        this.l1Hit = Counter.builder("cache.requests").tag("layer", "l1").tag("result", "hit").register(registry);
        this.l2Hit = Counter.builder("cache.requests").tag("layer", "l2").tag("result", "hit").register(registry);
        this.dbLoad = Counter.builder("cache.requests").tag("layer", "db").tag("result", "load").register(registry);
        this.degraded = Counter.builder("cache.degraded").register(registry);
    }

    @PostConstruct
    void wireInvalidation() {
        bus.bindLocalInvalidator(l1::invalidate);
    }

    public Optional<Article> get(long id) {
        if (!cacheSwitch.enabled()) {
            dbLoad.increment();
            return repo.findById(id);
        }

        Optional<Article> local = l1.getIfPresent(id);
        if (local != null) {
            l1Hit.increment();
            return local;
        }

        if (gate.available()) {
            String raw;
            try {
                raw = redis.opsForValue().get(key(id));
            } catch (Exception e) {
                degraded.increment();
                log.warn("L2 读取失败，降级直连 DB: {}", e.toString());
                raw = null;
            }
            if (raw != null) {
                l2Hit.increment();
                Optional<Article> value = decode(raw);
                l1.put(id, value);
                return value;
            }
        }

        if (!singleFlightEnabled) {
            return loadAndFill(id);
        }
        return singleFlight.execute("article:" + id, () -> loadAndFill(id));
    }

    private Optional<Article> loadAndFill(long id) {
        dbLoad.increment();
        Optional<Article> value = repo.findById(id);
        fill(id, value);
        return value;
    }

    private void fill(long id, Optional<Article> value) {
        l1.put(id, value);
        if (!gate.available()) {
            return;
        }
        try {
            if (value.isPresent()) {
                redis.opsForValue().set(key(id), mapper.writeValueAsString(value.get()), L2_TTL);
            } else {
                // 空值缓存，防穿透。TTL 必须短：否则新建的数据在 TTL 内查不到。
                redis.opsForValue().set(key(id), NULL_SENTINEL, L2_NULL_TTL);
            }
        } catch (Exception e) {
            degraded.increment();
            log.warn("L2 回填失败: {}", e.toString());
        }
    }

    public boolean update(long id, String title, String content) {
        int rows = repo.update(id, title, content, System.currentTimeMillis() / 1000);
        if (rows == 0) {
            return false;
        }
        evict(id);
        if (gate.available()) {
            try {
                bus.broadcast(id);
            } catch (Exception e) {
                degraded.increment();
                log.warn("失效广播失败: {}", e.toString());
            }
        }
        return true;
    }

    public void evict(long id) {
        l1.invalidate(id);
        if (!gate.available()) {
            return;
        }
        try {
            redis.delete(key(id));
        } catch (Exception e) {
            degraded.increment();
            log.warn("L2 删除失败: {}", e.toString());
        }
    }

    public void flushLocal() {
        l1.invalidateAll();
    }

    private Optional<Article> decode(String raw) {
        if (NULL_SENTINEL.equals(raw)) {
            return Optional.empty();
        }
        try {
            return Optional.of(mapper.readValue(raw, Article.class));
        } catch (Exception e) {
            log.warn("L2 反序列化失败，按未命中处理: {}", e.toString());
            return Optional.empty();
        }
    }

    private String key(long id) {
        return "article:" + id;
    }

    public Map<String, Object> stats() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("l1Size", l1.estimatedSize());
        m.put("l1Hit", l1Hit.count());
        m.put("l2Hit", l2Hit.count());
        m.put("dbLoad", dbLoad.count());
        m.put("degraded", degraded.count());
        m.put("invalidationReceived", bus.receivedCount());
        m.put("invalidationLatencyMs", bus.latencyMeanMs());
        m.put("invalidationLatencyMaxMs", bus.latencyMaxMs());
        m.put("invalidationSamples", bus.latencyCount());
        m.put("inFlight", singleFlight.inFlightCount());
        m.put("redisDown", gate.isDown());
        m.put("cacheEnabled", cacheSwitch.enabled());
        m.put("singleFlightEnabled", singleFlightEnabled);
        return m;
    }
}
