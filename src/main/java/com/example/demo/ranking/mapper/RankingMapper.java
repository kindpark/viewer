package com.example.demo.ranking.mapper;

import com.example.demo.ranking.dto.LatestRankingRow;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface RankingMapper {
    List<LatestRankingRow> findLatestRanking(@Param("eventId") Integer eventId);
}