package com.example.demo.ranking.service;

import lombok.RequiredArgsConstructor;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;

/** 새 스냅샷을 저장한 뒤 랭킹 조회 캐시를 비운다 */
@Component
@RequiredArgsConstructor
public class RankingCacheEvictor {

    private static final List<String> CACHE_NAMES = List.of("latestRanking", "singleRankTrend");

    private final CacheManager cacheManager;

    /** 트랜잭션 안에서는 커밋된 뒤에, 밖에서는 즉시 비운다 */
    public void evictAfterCommit() {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            evict();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                evict();
            }
        });
    }

    private void evict() {
        for (String name : CACHE_NAMES) {
            Cache cache = cacheManager.getCache(name);
            if (cache != null) cache.clear();
        }
    }
}
