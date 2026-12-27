package com.example.demo.collector.service;

import com.example.demo.collector.dto.RankingResponseDto;
import com.example.demo.event.entity.Event;
import com.example.demo.ranking.repository.EventRankingSnapshotRepository;
import com.example.demo.event.repository.EventRepository;
import com.example.demo.ranking.service.RankingCacheEvictor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.cglib.core.Local;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

import java.sql.Timestamp;
import java.sql.Types;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * 수집을 시작하기 전의 지난 이벤트를 가져와 저장하는 일회성 작업.
 *
 * - backfill.enabled=true 일 때만 동작한다. (Docker: -e BACKFILL_ENABLED=true)
 * - 이벤트마다 sekai.best의 시점 목록을 받아 시점 N개(기본 15개)를 고르고, 그 시점의 랭킹을 받아 저장한다.
 *   N=1이면 마지막 시점(최종 순위) 하나만 받는다.
 * - 이미 저장된 시점은 건너뛰고 빠진 시점만 채우므로 다시 실행해도 안전하다. (중간에 멈췄다면 이어서 진행).
 * - 최종 집계 전인 이벤트는 건너뛴다. 종료 30분 뒤부터 대상이 된다.
 * - 요청 사이에 간격을 두고, 429/403이 오면 즉시 중단한다.
 * - 끝나면 BACKFILL_ENABLED를 제거하고 컨테이너를 다시 띄우도록 한다.
 *
 * 환경 변수: BACKFILL_ENABLED, BACKFILL_FROM(기본 1), BACKFILL_TO(기본 0 = DB의 최신 이벤트까지),
 *            BACKFILL_SAMPLES(기본 15), BACKFILL_DELAY(요청 간격 ms, 기본 1000)
 */
@Component
@ConditionalOnProperty(prefix = "backfill", name = "enabled", havingValue = "true")
@RequiredArgsConstructor
@Slf4j
public class PastEventBackfillRunner {

    private static final String TIME_URL = "https://api.sekai.best/event/{eventId}/rankings/time?region=jp";
    private static final String RANKING_URL =
            "https://api.sekai.best/event/{eventId}/rankings?region=jp&timestamp={timestamp}";
    private static final int MAX_CONSECUTIVE_FAILURES = 5;
    /** 종료 시각을 모르는 이벤트는 마지막 시점이 이보다 최근이면 진행 중으로 본다 */
    private static final Duration ONGOING_THRESHOLD = Duration.ofHours(2);

    private static final String INSERT_SQL =
            "INSERT INTO event_ranking_snapshot " +
                    "(event_id, user_id, user_name, rank_num, score, recorded_at, card_id, card_level, after_training) " +
                    "VALUES (?,?,?,?,?,?,?,?,?)";

    private static final String INSERT_PLAYER_SQL =
            "INSERT INTO player (user_id, name) VALUES (?, ?) " +
                    "ON CONFLICT (user_id) DO UPDATE SET name = EXCLUDED.name";

    private final RestTemplate restTemplate = buildRestTemplate();
    private final ObjectMapper objectMapper = new ObjectMapper();

    private final EventRankingSnapshotRepository snapshotRepository;
    private final EventRepository eventRepository;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate txTemplate;
    // 캐시 삭제
    private final RankingCacheEvictor cacheEvictor;

    @Value("${backfill.from:1}")
    private int fromEvent;
    @Value("${backfill.to:0}")
    private int toEvent;
    @Value("${backfill.samples:15}")
    private int samplesPerEvent;
    @Value("${backfill.delay:1000}")
    private long delayMs;

    private record Stamp(Instant instant, String raw) {
    }

    private record Row(int eventId, long userId, String userName, int rank, long score,
                       LocalDateTime recordedAt, Long cardId, Integer cardLevel, Boolean afterTraining) {
    }

    /** 웹 서버 기동을 막지 않도록 별도 스레드에서 실행 */
    @EventListener(ApplicationReadyEvent.class)
    public void startAsync() {
        Thread t = new Thread(this::run, "backfill");
        t.setDaemon(true);
        t.start();
    }

    private void run() {
        int lastEvent = toEvent > 0 ? toEvent : findLatestEventId();
        if (lastEvent < fromEvent) {
            log.error("[backfill] 대상 이벤트가 없습니다 ({}~{}). event 테이블이 비어 있다면 BACKFILL_TO를 지정하세요.",
                    fromEvent, lastEvent);
            return;
        }
        int total = lastEvent - fromEvent + 1;
        log.info("[backfill] 시작: 이벤트 {}~{}, 이벤트당 시점 {}개, 요청 간격 {}ms",
                fromEvent, lastEvent, samplesPerEvent, delayMs);

        int imported = 0;
        int skipped = 0;
        int failed = 0;
        int consecutiveFailures = 0;
        for (int eventId = fromEvent; eventId <= lastEvent; eventId++) {
            int order = eventId - fromEvent + 1;
            try {
                if (importEvent(eventId, order, total)) {
                    imported++;
                } else {
                    skipped++;
                }
                consecutiveFailures = 0;

            } catch (HttpClientErrorException e) {
                int code = e.getStatusCode().value();
                if (code == 429 || code == 403) {
                    log.error("[backfill] HTTP {} 응답으로 즉시 중단합니다 (event {}). 잠시 뒤 다시 실행하세요.", code, eventId);
                    return;
                }
                log.warn("[backfill] event {} 건너뜀 (HTTP {})", eventId, code);
                skipped++;

            } catch (Exception e) {
                failed++;
                consecutiveFailures++;
                log.error("[backfill] event {} 실패", eventId, e);
                if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                    log.error("[backfill] {}번 연속 실패로 중단합니다.", MAX_CONSECUTIVE_FAILURES);
                    return;
                }
            }
        }
        log.info("[backfill] 종료: 이벤트 저장 {}개, 건너뜀 {}개, 실패 {}개", imported, skipped, failed);
    }

    private boolean importEvent(int eventId, int order, int total) throws Exception {
        // 종료 시각을 알면 API를 부르기 전에 판단한다
        LocalDateTime aggregateAt = eventRepository.findById(eventId).map(Event::getAggregateAt).orElse(null);
        // 종료 시간을 안다면 API를 부르기 전 판단
        if (aggregateAt != null && isBeforeFinal(aggregateAt)) {
            log.info("[backfill] event {}: 아직 최종 집계 전이라 건너뜀 ({}/{})", eventId, order, total);
            return false;
        }

        List<Stamp> stamps = fetchStamps(eventId);
        sleep();
        if (stamps.isEmpty()) {
            log.warn("[backfill] event {}: 시점 목록이 비어 있어 건너뜀", eventId);
            return false;
        }

        // 종료 시각을 모르면(null이거나 event 행이 없음) 마지막 시점이 최근인지로 판단한다
        Stamp lastStamp = stamps.getLast();
        if (aggregateAt == null && isRecent(lastStamp)) {
            log.info("[backfill] event {}: 종료 시각을 모르고 최근까지 집계 중이라 건너뜀 ({}/{})", eventId, order, total);
            return false;
        }

        List<Stamp> picked = pickEvenly(stamps, samplesPerEvent);
        List<LocalDateTime> savedTimes = snapshotRepository.findDistinctRecordedAtByEventId(eventId);
        List<Row> rows = new ArrayList<>();
        Set<LocalDateTime> usedTimes = new HashSet<>();

        int requestedTimes = 0; // 실제로 API에 요청한 시점 수 (로그용)

        for (Stamp stamp : picked) {
            // Stamp(Instant) -> 도쿄 시간 기준 LocalDateTime(분 단위 절사) 변환
            LocalDateTime recordedAt = stamp.instant()
                    .atZone(ZoneId.of("Asia/Tokyo"))
                    .toLocalDateTime()
                    .truncatedTo(ChronoUnit.MINUTES);
            if (!usedTimes.add(recordedAt)) continue; // 같은 분에 겹치는 시점은 한 번만
            // 마지막 시점(최종 순위)과 일반 시점(중간 추이)의 중복 판별 기준을 분리:
            // 일반 시점 기준(±15분 오차 허용)을 마지막 시점에도 쓰면, 종료 10분 전 데이터 때문에 최종 순위 수집이 누락될 수 있음
            boolean saved = stamp.equals(lastStamp)
                    ? finalSaved(savedTimes, recordedAt)
                    : alreadySaved(savedTimes, recordedAt);

            if(saved) continue;
            requestedTimes++;
            List<RankingResponseDto.RankingItem> items = fetchRankings(eventId, stamp.raw());
            sleep();

            for (RankingResponseDto.RankingItem item : items) {
                if (!RankingCollectPolicy.isTarget(item)) continue;
                rows.add(toRow(eventId, recordedAt, item));
            }
        }

        if (requestedTimes == 0) {
            log.info("[backfill] event {}: 이미 모두 저장되어 있어 건너뜀 ({}/{})", eventId, order, total);
            return false;
        }
        if (rows.isEmpty()) {
            log.warn("[backfill] event {}: 시점 {}개를 요청했지만 API에 저장할 랭킹이 없음", eventId, requestedTimes);
            return false;
        }

        if (!eventRepository.existsById(eventId)) {
            eventRepository.save(new Event(eventId)); // 목록에 보이려면 event 행이 필요
        }
        // 이벤트 하나는 한 트랜잭션: 실패하면 그 이벤트만 통째로 취소되어 다음 실행 때 다시 시도됨
        // player 먼저 저장 후 snapshot 저장
        txTemplate.executeWithoutResult(status -> {
            insertPlayers(rows);
            insertRows(rows);
            // 캐시 삭제
            cacheEvictor.evictAfterCommit();;
        });
        long savedTimeCount = rows.stream().map(Row::recordedAt).distinct().count();
        log.info("[backfill] event {} 저장 완료: 시점 {}개, 행 {}개 ({}/{})",
                eventId, savedTimeCount, rows.size(), order, total);
        return true;
    }

    private int findLatestEventId() {
        return eventRepository.findAllByOrderByEventIdDesc().stream()
                .findFirst().map(Event::getEventId).orElse(0);
    }

    /** 종료 직후에는 순위가 더 바뀔 수 있어, 수집기와 같은 유예 시간이 지나야 최종으로 본다 */
    private boolean isBeforeFinal(LocalDateTime aggregateAt) {
        LocalDateTime finalAt = aggregateAt.plusMinutes(RankingCollectPolicy.FINAL_SNAPSHOT_DELAY_MINUTES);
        return LocalDateTime.now(RankingCollectPolicy.ZONE).isBefore(finalAt);
    }

    private boolean isRecent(Stamp lastStamp) {
        return lastStamp.instant().isAfter(Instant.now().minus(ONGOING_THRESHOLD));
    }

    // ───────────────────────── 외부 호출 ─────────────────────────

    /** 시점 목록: 응답 형식을 정확히 몰라서, JSON 안에서 배열을 찾아 문자열 또는 timestamp 필드를 읽는다 */
    private List<Stamp> fetchStamps(int eventId) throws Exception {
        String body = get(TIME_URL, eventId);
        if (body == null || body.isBlank()) return List.of();

        JsonNode array = findArray(objectMapper.readTree(body));
        if (array == null) {
            log.warn("[backfill] event {} 시점 목록 형식을 알 수 없음: {}", eventId, abbreviate(body));
            return List.of();
        }

        List<Stamp> list = new ArrayList<>();
        for (JsonNode node : array) {
            String raw = textOf(node);
            if (raw == null) continue;
            Instant instant = parseInstant(raw);
            if (instant != null) list.add(new Stamp(instant, raw));
        }
        list.sort(Comparator.comparing(Stamp::instant));
        return list;
    }

    private List<RankingResponseDto.RankingItem> fetchRankings(int eventId, String rawTimestamp) throws Exception {
        String body = get(RANKING_URL, eventId, rawTimestamp);
        if (body == null || body.isBlank()) return List.of();

        RankingResponseDto dto = objectMapper.readValue(body, RankingResponseDto.class);
        if (dto.getData() == null || dto.getData().getEventRankings() == null) return List.of();
        return dto.getData().getEventRankings();
    }

    private String get(String url, Object... uriVariables) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("User-Agent", "sekai-viewer-backfill/1.0 (one-time import)");
        headers.set("Accept", "application/json");
        ResponseEntity<String> response = restTemplate.exchange(
                url, HttpMethod.GET, new HttpEntity<Void>(headers), String.class, uriVariables);
        return response.getBody();
    }

    // ───────────────────────── 저장 ─────────────────────────

    private Row toRow(int eventId, LocalDateTime recordedAt, RankingResponseDto.RankingItem item) {
        long userId = RankingCollectPolicy.resolveUserId(item);
        RankingResponseDto.UserCard card = item.getUserCard();
        return new Row(
                eventId, userId, item.getName(), item.getRank(), item.getScoreAsLong(), recordedAt,
                card != null ? card.getCardId() : null,
                card != null ? card.getLevel() : null,
                card != null ? item.isAfterTrainingImage() : null);
    }

    private void insertPlayers(List<Row> rows) {
        Map<Long, String> playerMap = new HashMap<>();
        for (Row r : rows) {
            playerMap.put(r.userId(), r.userName());
        }

        List<Map.Entry<Long, String>> players = new ArrayList<>(playerMap.entrySet());

        jdbcTemplate.batchUpdate(INSERT_PLAYER_SQL, players, 200, (ps, entry) -> {
            ps.setLong(1, entry.getKey());
            ps.setString(2, entry.getValue());
        });
    }

    /** JDBC 배치 insert (IDENTITY 키라서 JPA saveAll은 건건이 나감). 컬럼명은 스프링 기본 네이밍 기준 */
    private void insertRows(List<Row> rows) {
        jdbcTemplate.batchUpdate(INSERT_SQL, rows, 200, (ps, r) -> {
            ps.setInt(1, r.eventId());
            ps.setLong(2, r.userId());
            ps.setString(3, r.userName());
            ps.setInt(4, r.rank());
            ps.setLong(5, r.score());
            ps.setTimestamp(6, Timestamp.valueOf(r.recordedAt()));
            ps.setObject(7, r.cardId(), Types.BIGINT);
            ps.setObject(8, r.cardLevel(), Types.INTEGER);
            ps.setObject(9, r.afterTraining(), Types.BOOLEAN);
        });
    }

    // ───────────────────────── 보조 ─────────────────────────

    /** 첫 시점과 마지막 시점을 포함해 n개를 균등하게 고른다. n=1이면 마지막 시점만. */
    private List<Stamp> pickEvenly(List<Stamp> list, int n) {
        if (n <= 1) return List.of(list.get(list.size() - 1));
        if (list.size() <= n) return list;

        Set<Integer> indexes = new LinkedHashSet<>();
        double step = (double) (list.size() - 1) / (n - 1);
        for (int i = 0; i < n; i++) {
            indexes.add((int) Math.round(i * step));
        }
        indexes.add(list.size() - 1);

        List<Stamp> result = new ArrayList<>();
        for (int index : indexes) result.add(list.get(index));
        return result;
    }

    private JsonNode findArray(JsonNode node) {
        if (node == null) return null;
        if (node.isArray()) return node;
        if (node.isObject()) {
            JsonNode data = node.get("data");
            if (data != null) {
                JsonNode found = findArray(data);
                if (found != null) return found;
            }
            Iterator<JsonNode> values = node.elements();
            while (values.hasNext()) {
                JsonNode value = values.next();
                if (value.isArray()) return value;
            }
        }
        return null;
    }

    private String textOf(JsonNode node) {
        if (node.isTextual() || node.isNumber()) return node.asText();
        if (node.isObject()) {
            JsonNode t = node.get("timestamp");
            if (t != null && !t.isNull()) return t.asText();
        }
        return null;
    }

    private Instant parseInstant(String raw) {
        try {
            if (raw.matches("\\d+")) {
                long v = Long.parseLong(raw);
                return raw.length() >= 13 ? Instant.ofEpochMilli(v) : Instant.ofEpochSecond(v);
            }
            return Instant.parse(raw);
        } catch (Exception e) {
            try {
                return OffsetDateTime.parse(raw).toInstant();
            } catch (Exception ex) {
                return null;
            }
        }
    }

    private String abbreviate(String text) {
        return text.length() <= 300 ? text : text.substring(0, 300) + "...";
    }

    private void sleep() {
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private boolean alreadySaved(List<LocalDateTime> savedTimes, LocalDateTime target) {
        Duration duration = Duration.ofMinutes(15);
        // savedTimes 중 하나라도 target과의 차이가 15분 이하이면 true
        Duration diff;
        for (LocalDateTime savedTime : savedTimes) {
            diff = Duration.between(savedTime, target).abs();
            if (diff.compareTo(duration) <= 0) {
                return true;
            }
        }
        return false;
    }
    /**
     * 마지막 시점 중복 판별하는 메서드이다.
     * API와 수집기 사이 미세 시차만 허용, (최종 시각 - 2분) 이상인 데이터가 있을 때만 이미 저장된 것으로 본다.
     *
     */
    private boolean finalSaved(List<LocalDateTime> savedTimes, LocalDateTime lastTime){
        LocalDateTime threshold = lastTime.minusMinutes(2);
        for(LocalDateTime savedTime : savedTimes){
            // threshold와 같거나 이후인 스냅샷이 존재한다면 true
            if(!savedTime.isBefore(threshold)){
                return true;
            }
        }
        return false;
    }
    private static RestTemplate buildRestTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5_000);
        factory.setReadTimeout(20_000);
        return new RestTemplate(factory);
    }
}
