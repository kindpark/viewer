package com.example.demo.ranking.dto;

import java.time.LocalDateTime;

public record LatestRankingRow(
        Long userId,
        String userName,
        Integer rankNum,
        Long score,
        LocalDateTime recordedAt,
        Long cardId,
        Integer cardLevel,
        Boolean afterTraining,
        // 카드 (DB에 없는 카드면 모두 null)
        Long masterCardId,
        String attrType,
        Integer rarity,
        String normalImageUrl,
        String afterTrainingImageUrl
) {
}
