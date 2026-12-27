package com.example.demo;

import com.example.demo.collector.service.SekaiDataCollector;
import com.example.demo.ranking.service.RankingService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest
@Transactional
class MapperTmpTest {
    @Autowired SekaiDataCollector collector;
    @Autowired RankingService rankingService;

    @Test
    void cards() { collector.syncCards(); }

    @Test
    void ranking() { collector.collectRankingData(); }

    @Test
    void latest() {
        collector.collectRankingData();
        var list = rankingService.getLatestRanking(231);
        System.out.println("조회 건수=" + list.size());
        System.out.println("카드 매핑=" + list.stream().filter(d -> d.getRarity() != null).count());
    }
}