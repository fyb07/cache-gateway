package com.musk.cache.web;

import com.musk.cache.cache.ArticleCacheService;
import com.musk.cache.cache.CacheSwitch;
import com.musk.cache.cache.RedisGate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 只服务于两件事：故障注入实验 + 指标查看。生产环境应加鉴权或直接下线。
 */
@RestController
@RequestMapping("/admin")
public class AdminController {

    private final ArticleCacheService cache;
    private final RedisGate gate;
    private final CacheSwitch cacheSwitch;
    private final StringRedisTemplate redis;

    public AdminController(ArticleCacheService cache, RedisGate gate, CacheSwitch cacheSwitch,
                           StringRedisTemplate redis) {
        this.cache = cache;
        this.gate = gate;
        this.cacheSwitch = cacheSwitch;
        this.redis = redis;
    }

    /** L1 + L2 同时清空：只有 L2 也空了，才会真正击穿到 DB（E3 用）。 */
    @PostMapping("/cache/clear")
    public Map<String, Object> clearAll() {
        cache.flushLocal();
        redis.getConnectionFactory().getConnection().serverCommands().flushDb();
        return Map.of("cleared", "l1+l2");
    }

    /** 缓存总开关：E1 baseline 用，关掉后所有读直达 DB。 */
    @PostMapping("/cache/switch")
    public Map<String, Object> switchCache(@RequestParam boolean enabled) {
        cacheSwitch.setEnabled(enabled);
        cache.flushLocal();
        return Map.of("cacheEnabled", cacheSwitch.enabled());
    }

    /** 清空本地缓存：模拟实例重启 / L1 全量失效。 */
    @PostMapping("/l1/flush")
    public Map<String, Object> flushLocal() {
        cache.flushLocal();
        return Map.of("l1", "flushed");
    }

    /** 模拟 Redis 整体不可用，验证降级路径。 */
    @PostMapping("/l2/switch")
    public Map<String, Object> switchRedis(@RequestParam boolean down) {
        gate.setDown(down);
        return Map.of("redisDown", gate.isDown());
    }

    @DeleteMapping("/cache/{id}")
    public Map<String, Object> evict(@PathVariable long id) {
        cache.evict(id);
        return Map.of("evicted", id);
    }

    @GetMapping("/stats")
    public Map<String, Object> stats() {
        return cache.stats();
    }
}
