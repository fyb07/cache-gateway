package com.musk.cache.web;

import com.musk.cache.cache.ArticleCacheService;
import com.musk.cache.model.Article;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/articles")
public class ArticleController {

    public record UpdateRequest(String title, String content) {
    }

    private final ArticleCacheService cache;

    public ArticleController(ArticleCacheService cache) {
        this.cache = cache;
    }

    @GetMapping("/{id}")
    public ResponseEntity<Article> get(@PathVariable long id) {
        return cache.get(id).map(ResponseEntity::ok).orElseGet(() -> ResponseEntity.notFound().build());
    }

    @PutMapping("/{id}")
    public ResponseEntity<Void> update(@PathVariable long id, @RequestBody UpdateRequest req) {
        boolean ok = cache.update(id, req.title(), req.content());
        return ok ? ResponseEntity.noContent().build() : ResponseEntity.notFound().build();
    }
}
