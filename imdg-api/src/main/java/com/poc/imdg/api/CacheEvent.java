package com.poc.imdg.api;

/** One entry event delivered to a {@link CacheEventListener}. */
public record CacheEvent(Type type, String key, String source) {

    public enum Type {
        CREATED, UPDATED, REMOVED, EXPIRED
    }
}
