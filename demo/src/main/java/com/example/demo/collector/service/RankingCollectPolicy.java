package com.example.demo.collector.service;

import com.example.demo.collector.dto.RankingResponseDto;

import java.time.ZoneId;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/** 실시간 수집과 백필이 반드시 똑같이 따라야 하는 규칙 */
final class RankingCollectPolicy {

    static final ZoneId ZONE = ZoneId.of("Asia/Tokyo");

    /** 이벤트 종료(aggregateAt) 후 이 시간이 지난 시점의 스냅샷을 최종본으로 본다 */
    static final int FINAL_SNAPSHOT_DELAY_MINUTES = 30;

    /** 저장하는 25개 등수: 1~10위와 주요 커트라인 */
    static final Set<Integer> TARGET_RANKS = Stream.concat(
            IntStream.rangeClosed(1, 10).boxed(),
            Stream.of(20, 30, 50, 100, 200, 300, 500, 1000, 2000, 3000, 5000, 10000, 30000, 50000, 100000)
    ).collect(Collectors.toUnmodifiableSet());

    private RankingCollectPolicy() {
    }

    static boolean isTarget(RankingResponseDto.RankingItem item) {
        return item.getRank() != null && TARGET_RANKS.contains(item.getRank());
    }

    /** API가 userId를 주지 않으면 이름 해시로 대체한다 (동명이인은 구분되지 않음) */
    static long resolveUserId(RankingResponseDto.RankingItem item) {
        return item.getUserId() != null
                ? item.getUserId()
                : Math.abs(String.valueOf(item.getName()).hashCode());
    }
}
