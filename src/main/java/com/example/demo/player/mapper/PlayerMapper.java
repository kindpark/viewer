package com.example.demo.player.mapper;

import com.example.demo.player.entity.Player;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.Collection;

@Mapper
public interface PlayerMapper {
    int upsertAll(@Param("players") Collection<Player> players);
}
