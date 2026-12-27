package com.example.demo.crawler.service; // 기존 파일의 package 줄에 맞추세요

import com.example.demo.crawler.dto.RankingResponseDto;
import com.example.demo.event.entity.Event;
import com.example.demo.ranking.repository.EventRankingSnapshotRepository;
import com.example.demo.event.repository.EventRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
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
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * 수집을 시작하기 전의 지난 이벤트(기본 1~218번)를 한 번만 가져와 저장하는 일회성 작업.
 *
 * - backfill.enabled=true 일 때만 동작한다. (Docker: -e BACKFILL_ENABLED=true)
 * - 이벤트마다 sekai.best의 시점 목록을 받아 시점 N개(기본 15개)를 고르고, 그 시점의 랭킹을 받아 저장한다.
 *   N=1이면 마지막 시점(최종 순위) 하나만 받는다.
 * - 이미 스냅샷이 있는 이벤트는 건너뛰므로 다시 실행해도 안전하다 (중간에 멈췄다면 이어서 진행).
 * - 요청 사이에 간격을 두고, 429/403이 오면 즉시 중단한다.
 * - 끝나면 BACKFILL_ENABLED를 제거하고 컨테이너를 다시 띄우세요.
 *
 * 환경 변수: BACKFILL_ENABLED, BACKFILL_FROM(기본 1), BACKFILL_TO(기본 218),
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
    private static final ZoneId ZONE = ZoneId.of("Asia/Tokyo"); // 기존 수집 코드와 같은 시간대
    private static final int MAX_CONSECUTIVE_FAILURES = 5;
    private static final Set<Integer> TARGET_RANKS = buildTargetRanks();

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

    @Value("${backfill.from:1}")
    private int fromEvent;
    @Value("${backfill.to:218}")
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
        int total = toEvent - fromEvent + 1;
        log.info("[backfill] 시작: 이벤트 {}~{}, 이벤트당 시점 {}개, 요청 간격 {}ms",
                fromEvent, toEvent, samplesPerEvent, delayMs);

        int imported = 0;
        int skipped = 0;
        int failed = 0;
        int consecutiveFailures = 0;

        for (int eventId = fromEvent; eventId <= toEvent; eventId++) {
            int order = eventId - fromEvent + 1;
            try {
                if (snapshotRepository.existsByEventId(eventId)) {
                    skipped++;
                    continue;
                }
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
        log.info("[backfill] 종료: 저장 {}건, 건너뜀 {}건, 실패 {}건", imported, skipped, failed);
    }

    private boolean importEvent(int eventId, int order, int total) throws Exception {
        List<Stamp> stamps = fetchStamps(eventId);
        sleep();
        if (stamps.isEmpty()) {
            log.warn("[backfill] event {}: 시점 목록이 비어 있어 건너뜀", eventId);
            return false;
        }

        List<Stamp> picked = pickEvenly(stamps, samplesPerEvent);
        List<Row> rows = new ArrayList<>();
        Set<LocalDateTime> usedTimes = new HashSet<>();

        for (Stamp stamp : picked) {
            LocalDateTime recordedAt = LocalDateTime.ofInstant(stamp.instant(), ZONE).truncatedTo(ChronoUnit.MINUTES);
            if (!usedTimes.add(recordedAt)) continue; // 같은 분에 겹치는 시점은 한 번만

            List<RankingResponseDto.RankingItem> items = fetchRankings(eventId, stamp.raw());
            sleep();

            for (RankingResponseDto.RankingItem item : items) {
                Integer rank = item.getRank();
                if (rank == null || !TARGET_RANKS.contains(rank)) continue;
                rows.add(toRow(eventId, recordedAt, item));
            }
        }

        if (rows.isEmpty()) {
            log.warn("[backfill] event {}: 저장할 랭킹이 없어 건너뜀", eventId);
            return false;
        }

        if (!eventRepository.existsById(eventId)) {
            eventRepository.save(new Event(eventId)); // 목록에 보이려면 event 행이 필요
        }
        // 이벤트 하나는 한 트랜잭션: 실패하면 그 이벤트만 통째로 취소되어 다음 실행 때 다시 시도됨
        //txTemplate.executeWithoutResult(status -> insertRows(rows));
        // 기존: txTemplate.executeWithoutResult(status -> insertRows(rows));
        // 변경: player 먼저 저장 후 snapshot 저장
        txTemplate.executeWithoutResult(status -> {
            insertPlayers(rows);
            insertRows(rows);
        });
        log.info("[backfill] event {} 저장 완료: 시점 {}개, 행 {}개 ({}/{})",
                eventId, usedTimes.size(), rows.size(), order, total);
        return true;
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
        long userId = item.getUserId() != null
                ? item.getUserId()
                : (long) Math.abs(String.valueOf(item.getName()).hashCode()); // 기존 수집 코드와 같은 방식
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

    private static RestTemplate buildRestTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5_000);
        factory.setReadTimeout(20_000);
        return new RestTemplate(factory);
    }

    /** 기존 수집과 같은 25개 등수 (1~10, 20, 30, 50, 100, 200, 300, 500, 1000, 2000, 3000, 5000, 10000, 30000, 50000, 100000) */
    private static Set<Integer> buildTargetRanks() {
        Set<Integer> ranks = new HashSet<>();
        for (int i = 1; i <= 10; i++) ranks.add(i);
        ranks.addAll(List.of(20, 30, 50, 100, 200, 300, 500, 1000, 2000, 3000, 5000, 10000, 30000, 50000, 100000));
        return Collections.unmodifiableSet(ranks);
    }

}