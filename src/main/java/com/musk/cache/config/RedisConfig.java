package com.musk.cache.config;

import com.musk.cache.cache.InvalidationBus;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 订阅容器的启动策略：不交给 Spring 生命周期自动启动，改为后台带重试地拉起。
 *
 * 原因：Redis 不可用时，容器随上下文启动会直接抛异常，把整个应用启动打断。
 * 但「Redis 挂了」恰恰是本项目要验证的降级场景——服务必须能起来，只是缓存层失效。
 * 因此容器不注册为 Bean（避免 SmartLifecycle 自动 start），由本类手动管理。
 */
@Configuration
public class RedisConfig {

    @Component
    public static class ListenerStarter implements ApplicationRunner {

        private static final Logger log = LoggerFactory.getLogger(ListenerStarter.class);

        private final RedisConnectionFactory factory;
        private final InvalidationBus bus;
        private final boolean broadcastEnabled;
        private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "redis-listener-starter");
            t.setDaemon(true);
            return t;
        });

        private volatile RedisMessageListenerContainer container;
        private volatile long lastWarnAt;

        public ListenerStarter(RedisConnectionFactory factory, InvalidationBus bus,
                               @Value("${cache.broadcast.enabled:true}") boolean broadcastEnabled) {
            this.factory = factory;
            this.bus = bus;
            this.broadcastEnabled = broadcastEnabled;
        }

        @Override
        public void run(ApplicationArguments args) {
            scheduler.scheduleWithFixedDelay(this::tick, 0, 5, TimeUnit.SECONDS);
        }

        private synchronized void tick() {
            if (!broadcastEnabled) {
                // E5 对照实验：关掉订阅，模拟「广播丢失」，此时不一致窗口退化为 L1 的 TTL
                return;
            }
            if (container != null && container.isRunning()) {
                return;
            }
            try {
                if (container == null) {
                    container = new RedisMessageListenerContainer();
                    container.setConnectionFactory(factory);
                    container.addMessageListener(bus, new ChannelTopic(InvalidationBus.CHANNEL));
                    // 手动 new 出来的容器不会走 Spring 生命周期，必须自己初始化
                    container.afterPropertiesSet();
                }
                container.start();
                log.info("失效广播订阅已建立");
            } catch (Exception e) {
                stopQuietly();
                container = null;
                long now = System.currentTimeMillis();
                if (now - lastWarnAt > 60_000) {
                    lastWarnAt = now;
                    log.warn("Redis 不可用，缓存降级为本地+DB，5s 后重试: {}", e.getClass().getSimpleName());
                }
            }
        }

        private void stopQuietly() {
            try {
                if (container != null) {
                    container.stop();
                    container.destroy();
                }
            } catch (Exception ignored) {
                // 关停失败不影响重试
            }
        }

        @PreDestroy
        void shutdown() {
            scheduler.shutdownNow();
            stopQuietly();
        }
    }
}
