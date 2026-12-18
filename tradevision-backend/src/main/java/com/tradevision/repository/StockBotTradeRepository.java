package com.tradevision.repository;

import com.tradevision.model.StockBotTrade;
import org.springframework.data.domain.Pageable;
import org.springframework.data.mongodb.repository.MongoRepository;

import java.time.Instant;
import java.util.List;

public interface StockBotTradeRepository extends MongoRepository<StockBotTrade, String> {
    List<StockBotTrade> findByUserIdAndStatus(String userId, String status);
    List<StockBotTrade> findByUserIdOrderByOpenedAtDesc(String userId, Pageable page);
    List<StockBotTrade> findByUserIdAndStatusAndClosedAtAfter(String userId, String status, Instant after);
    boolean existsByUserIdAndLiveTrueAndStatus(String userId, String status);
}
