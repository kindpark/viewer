package com.example.demo.ranking.controller;

import com.example.demo.ranking.dto.CutoffTrendResponseDto;
import com.example.demo.ranking.dto.SnapshotDto;
import com.example.demo.event.entity.Event;
import com.example.demo.event.service.EventService;
import com.example.demo.player.service.PlayerService;
import com.example.demo.ranking.service.RankingService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/events")
@RequiredArgsConstructor
@CrossOrigin(origins = "*")
public class RankingController {
    private final RankingService service;
    private final PlayerService playerService;
    private final EventService eventService;

    @GetMapping("/{eventId}/latest")
    public List<SnapshotDto> getLastestRanking(@PathVariable Integer eventId){
        return service.getLatestRanking(eventId);
    }
    @GetMapping("/{eventId}/cutoffs")
    public CutoffTrendResponseDto getCutoffTrends(
            @PathVariable Integer eventId,
            @RequestParam(value="ranks") List<String> ranksParam) {

        List<Integer> ranks = ranksParam.stream()
                .flatMap(r -> Arrays.stream(r.split(",")))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .map(Integer::parseInt)
                .distinct()
                .collect(Collectors.toList());

        return service.getCutoffTrends(eventId, ranks);
    }
    @GetMapping("/test/player/{userId}")
    public String getRawPlayerData(@PathVariable Long userId) {
        return playerService.getRawJson(userId)
                .orElse("해당 유저 데이터가 DB에 없습니다.");
    }
    @GetMapping
    public ResponseEntity<List<Event>> getAllEvents() {
        // DB에 동기화된 전체 이벤트 목록 (최신순)
        return ResponseEntity.ok(eventService.getAllEvents());
    }
    // 최신(현재) 이벤트 정보 조회 API
    @GetMapping("/current")
    public ResponseEntity<Event> getCurrentEvent() {
        return eventService.getLatestEvent()
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }
}
