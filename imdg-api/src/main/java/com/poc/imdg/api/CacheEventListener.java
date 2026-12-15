package com.poc.imdg.api;

@FunctionalInterface
public interface CacheEventListener {

    void onEvent(CacheEvent event);
}
