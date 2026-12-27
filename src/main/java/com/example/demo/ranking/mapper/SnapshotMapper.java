package com.example.demo.ranking.mapper;

import com.example.demo.ranking.entity.EventRankingSnapshot;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface SnapshotMapper {
    int insertAll(@Param("snapshots") List<EventRankingSnapshot> snapshots);
}
