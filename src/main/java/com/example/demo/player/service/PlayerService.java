package com.example.demo.player.service;

import com.example.demo.player.entity.Player;
import com.example.demo.player.repository.PlayerRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Optional;

@Service
@RequiredArgsConstructor
public class PlayerService {

    private final PlayerRepository playerRepository;

    public Optional<String> getRawJson(Long userId) {
        return playerRepository.findById(userId).map(Player::getRowJson);
    }
}
