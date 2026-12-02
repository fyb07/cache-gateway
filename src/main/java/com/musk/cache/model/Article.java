package com.musk.cache.model;

/**
 * 知识库文章。读多写少，典型的缓存友好型负载。
 */
public record Article(long id, String title, String content, long updatedAt) {
}
