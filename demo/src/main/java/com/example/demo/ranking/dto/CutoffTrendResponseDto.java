package com.example.demo.ranking.dto;

import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

@Getter
@AllArgsConstructor
public class CutoffTrendResponseDto{
    private Integer eventId;
    private List<RankTrendPoint> trendData;

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RankTrendPoint{
        private LocalDateTime timestamp;
        private Map<Integer, Long> rankScores;
    }
}
