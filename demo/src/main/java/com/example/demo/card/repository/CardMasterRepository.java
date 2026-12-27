package com.example.demo.card.repository;

import com.example.demo.card.entity.CardMaster;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CardMasterRepository extends JpaRepository<CardMaster, Long> {
}