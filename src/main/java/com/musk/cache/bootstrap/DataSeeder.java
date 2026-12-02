package com.musk.cache.bootstrap;

import com.musk.cache.repo.ArticleRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.ApplicationArguments;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 造 5000 条文章，模拟真实知识库体量。数据量和分布直接影响缓存命中率的可信度。
 */
@Component
public class DataSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DataSeeder.class);
    private static final int TOTAL = 5000;

    private final JdbcTemplate jdbc;
    private final ArticleRepository repo;

    public DataSeeder(JdbcTemplate jdbc, ArticleRepository repo) {
        this.jdbc = jdbc;
        this.repo = repo;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (repo.count() >= TOTAL) {
            log.info("已有 {} 条数据，跳过初始化", repo.count());
            return;
        }
        long now = System.currentTimeMillis() / 1000;
        List<Object[]> batch = new ArrayList<>(TOTAL);
        for (int i = 1; i <= TOTAL; i++) {
            String title = "知识库条目-" + i;
            String content = "这是第 " + i + " 条内容，用于压测与一致性实验。".repeat(6);
            batch.add(new Object[]{i, title, content, now});
        }
        jdbc.batchUpdate("insert into article(id, title, content, updated_at) values (?,?,?,?)", batch);
        log.info("初始化完成，共 {} 条", repo.count());
    }
}
