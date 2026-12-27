package com.example.demo.event.service;

import com.example.demo.event.entity.Event;
import com.example.demo.event.repository.EventRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;

@Service
@RequiredArgsConstructor
public class EventService {

    private final EventRepository eventRepository;

    /** DB에 동기화된 전체 이벤트 (최신순) */
    public List<Event> getAllEvents() {
        return eventRepository.findAllByOrderByEventIdDesc();
    }

    /** 번호가 가장 큰 이벤트 */
    public Optional<Event> getLatestEvent() {
        return getAllEvents().stream().findFirst();
    }
}
