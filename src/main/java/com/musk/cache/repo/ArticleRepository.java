package com.musk.cache.repo;

import com.musk.cache.model.Article;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public class ArticleRepository {

    private static final RowMapper<Article> MAPPER = (rs, i) -> new Article(
            rs.getLong("id"),
            rs.getString("title"),
            rs.getString("content"),
            rs.getLong("updated_at"));

    private final JdbcTemplate jdbc;

    public ArticleRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Article> findById(long id) {
        List<Article> rows = jdbc.query(
                "select id, title, content, updated_at from article where id = ?", MAPPER, id);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public int update(long id, String title, String content, long updatedAt) {
        return jdbc.update(
                "update article set title = ?, content = ?, updated_at = ? where id = ?",
                title, content, updatedAt, id);
    }

    public long count() {
        Long n = jdbc.queryForObject("select count(*) from article", Long.class);
        return n == null ? 0 : n;
    }
}
