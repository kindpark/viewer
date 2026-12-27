package com.example.demo.card.mapper;

import com.example.demo.card.entity.Card;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface CardMapper {
    int upsertAll(@Param("cards") List<Card> cards);
}
