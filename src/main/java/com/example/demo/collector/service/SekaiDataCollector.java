package com.example.demo.collector.service;

import com.example.demo.card.mapper.CardMapper;
import com.example.demo.collector.dto.CardJsonDto;
import com.example.demo.collector.dto.EventJsonDto;
import com.example.demo.collector.dto.RankingResponseDto;
import com.example.demo.card.entity.Card;
import com.example.demo.event.entity.Event;
import com.example.demo.player.mapper.PlayerMapper;
import com.example.demo.ranking.entity.EventRankingSnapshot;
import com.example.demo.player.entity.Player;
import com.example.demo.ranking.mapper.SnapshotMapper;
import com.example.demo.ranking.repository.EventRankingSnapshotRepository;
import com.example.demo.event.repository.EventRepository;
import com.example.demo.ranking.service.RankingCacheEvictor;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;

/** 외부 JSON API를 주기적으로 호출해 이벤트·카드·랭킹을 DB에 동기화한다 */
@Component
@RequiredArgsConstructor
@Slf4j
public class SekaiDataCollector {
    // 기존: private final RestTemplate restTemplate = new RestTemplate();
    private final RestTemplate restTemplate = buildRestTemplate();
    private final EventRankingSnapshotRepository snapshotRepository;
    private final PlayerMapper playerMapper;
    private final SnapshotMapper snapshotMapper;
    private final EventRepository eventRepository;
    private final CardMapper cardMapper;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final RankingCacheEvictor cacheEvictor;
    private final TransactionTemplate transactionTemplate;
    private static final String EVENTS_JSON_URL =
            "https://raw.githubusercontent.com/Sekai-World/sekai-master-db-diff/main/events.json";
    private static final String CARDS_JSON_URL =
            "https://raw.githubusercontent.com/Sekai-World/sekai-master-db-diff/main/cards.json";
    private static final String CDN_THUMB_URL =
            "https://storage.sekai.best/sekai-jp-assets/thumbnail/chara/";
    private static final String RANKING_API_URL = "https://api.sekai.best/event/live?region=jp";

    private static final long COLLECT_INTERVAL_MS = 5 * 60 * 1000;
    private static final long COLLECT_INITIAL_DELAY_MS = 10 * 60 * 1000;

    @Scheduled(cron = "0 0 4 * * *")
    public void syncMasterData() {
        syncEvents();
        syncCards();
    }

    public void syncEvents() {
        try {
            String json = restTemplate.getForObject(EVENTS_JSON_URL, String.class);
            if (json == null || json.isBlank()) return;

            EventJsonDto[] events = objectMapper.readValue(json, EventJsonDto[].class);
            for (EventJsonDto dto : events) {
                if (dto.getId() == null || dto.getStartAt() == null || dto.getAggregateAt() == null) continue;

                LocalDateTime start = toLocal(dto.getStartAt());
                LocalDateTime aggregate = toLocal(dto.getAggregateAt());

                Event event = eventRepository.findById(dto.getId())
                        .orElse(new Event(dto.getId(), dto.getName(), start, aggregate));
                event.updateInfo(dto.getName(), start, aggregate);
                eventRepository.save(event);
            }
            log.info("이벤트 마스터 동기화 완료 ({}건)", events.length);
        } catch (Exception e) {
            log.error("이벤트 마스터 동기화 에러", e);
        }
    }

    /** cards.json → card_master 테이블 (이미지는 다운로드하지 않고 CDN URL만 저장) */
    public void syncCards() {
        try {
            String json = restTemplate.getForObject(CARDS_JSON_URL, String.class);
            if (json == null || json.isBlank()) return;

            CardJsonDto[] cards = objectMapper.readValue(json, CardJsonDto[].class);
            List<Card> entities = new ArrayList<>();

            for (CardJsonDto dto : cards) {
                if (dto.getId() == null || dto.getAssetbundleName() == null) continue;
                String asset = dto.getAssetbundleName();

                entities.add(new Card(
                        dto.getId(),
                        dto.getCharacterId(),
                        dto.getAttrType(),
                        dto.resolveRarity(),
                        asset,
                        CDN_THUMB_URL + asset + "_normal.webp",
                        CDN_THUMB_URL + asset + "_after_training.webp"
                ));
            }
            if(entities.isEmpty()){
                log.warn("엔티티가 없음");
                return;
            }
            cardMapper.upsertAll(entities);
            log.info("카드 마스터 동기화 완료 ({}건)", entities.size());
        } catch (Exception e) {
            log.error("카드 마스터 동기화 에러", e);
        }
    }

    /** 기동 10분 뒤부터 5분마다 실시간 랭킹을 수집한다 */
    @Scheduled(fixedRate = COLLECT_INTERVAL_MS, initialDelay = COLLECT_INITIAL_DELAY_MS)
    public void collectRankingData() {
        log.info("=== 랭킹 데이터 수집 시작 ===");
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.set("User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/154.0.0.0 Safari/537.36");
            headers.set("Accept", "application/json, text/plain, */*");

            // 외부 API 통신은 트랜젝션 밖에서 수행
            ResponseEntity<RankingResponseDto> response = restTemplate.exchange(
                    RANKING_API_URL, HttpMethod.GET, new HttpEntity<Void>(headers), RankingResponseDto.class);

            RankingResponseDto body = response.getBody();
            if (body == null || body.getData() == null || body.getData().getEventRankings() == null) return;

            List<RankingResponseDto.RankingItem> rankings = body.getData().getEventRankings();
            if (rankings.isEmpty()) return;

            Integer currentEventId = rankings.get(0).getEventId();

            // 처음 보는 이벤트면 이름을 가져오기 위해 이벤트 마스터를 즉시 동기화
            Event event = eventRepository.findById(currentEventId).orElse(null);
            if (event == null) {
                syncEvents();
                event = eventRepository.findById(currentEventId)
                        .orElseGet(() -> eventRepository.save(new Event(currentEventId)));
            }

            LocalDateTime now = LocalDateTime.now(RankingCollectPolicy.ZONE).truncatedTo(ChronoUnit.MINUTES);
            if (snapshotRepository.existsByEventIdAndRecordedAt(currentEventId, now)) {
                log.info("이미 {} 시각 스냅샷이 있어 수집 생략", now);
                return;
            }
            // 이벤트 종료 후: 최종 스냅샷이 이미 저장됐으면 더 쌓지 않음 (이전 이벤트는 그대로 보존)
            if (event.getAggregateAt() != null && now.isAfter(event.getAggregateAt())) {
                LocalDateTime finalAfter = event.getAggregateAt().plusMinutes(RankingCollectPolicy.FINAL_SNAPSHOT_DELAY_MINUTES);
                if (snapshotRepository.existsByEventIdAndRecordedAtGreaterThanEqual(currentEventId, finalAfter)) {
                    log.info("이벤트 {} 종료 및 최종 집계 저장 완료 - 수집 생략", currentEventId);
                    return;
                }
            }

            List<EventRankingSnapshot> snapshotList = new ArrayList<>();
            Map<Long, Player> playerMap = new HashMap<>();

            for (RankingResponseDto.RankingItem item : rankings) {
                if (!RankingCollectPolicy.isTarget(item)) continue;

                String userName = item.getName();
                Long userId = RankingCollectPolicy.resolveUserId(item);

                RankingResponseDto.UserCard card = item.getUserCard();

                snapshotList.add(new EventRankingSnapshot(
                        currentEventId,
                        userId,
                        userName,
                        item.getRank(),
                        item.getScoreAsLong(),
                        now,
                        card != null ? card.getCardId() : null,
                        card != null ? card.getLevel() : null,
                        card != null ? item.isAfterTrainingImage() : null
                ));

                String rawJson = null;
                try {
                    rawJson = objectMapper.writeValueAsString(item);
                } catch (Exception e) {
                    log.warn("RankingItem JSON 직렬화 실패 userId: {}", userId);
                }
                playerMap.put(userId, new Player(userId, userName, rawJson));
            }

            if (!snapshotList.isEmpty()) {
                transactionTemplate.executeWithoutResult(status -> {
                    playerMapper.upsertAll(playerMap.values());
                    snapshotMapper.insertAll(snapshotList);
                    cacheEvictor.evictAfterCommit();
                });
                log.info("랭킹 수집 완료: event {} / {}건 스냅샷, {}명 유저", currentEventId,
                        snapshotList.size(), playerMap.size());
            }

        } catch (Exception e) {
            log.error("랭킹 수집 중 오류 발생", e);
        }
    }

    private LocalDateTime toLocal(long epochMillis) {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), RankingCollectPolicy.ZONE);
    }

    // 연결, 종료시간을 설정한 커스텀 restTemplate
    private static RestTemplate buildRestTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(5));  // 연결 타임아웃 (5초)
        factory.setReadTimeout(Duration.ofSeconds(10));    // 읽기 타임아웃 (10초)
        return new RestTemplate(factory);
    }
}
