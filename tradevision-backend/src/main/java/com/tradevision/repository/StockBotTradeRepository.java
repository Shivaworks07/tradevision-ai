package com.tradevision.repository;

import com.tradevision.model.StockBotTrade;
import org.springframework.data.domain.Pageable;
import org.springframework.data.mongodb.repository.MongoRepository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

public interface StockBotTradeRepository extends MongoRepository<StockBotTrade, String>, StockBotTradeRepositoryCustom {
    List<StockBotTrade> findByUserIdAndStatus(String userId, String status);
    List<StockBotTrade> findByUserIdAndStatusIn(String userId, Collection<String> statuses);
    List<StockBotTrade> findByStatusIn(Collection<String> statuses);
    List<StockBotTrade> findByUserIdOrderByOpenedAtDesc(String userId, Pageable page);
    List<StockBotTrade> findByUserIdAndStatusAndClosedAtAfter(String userId, String status, Instant after);
    boolean existsByBuyOrderIdOrSellOrderId(String buyOrderId, String sellOrderId);
    boolean existsByStopOrderId(String stopOrderId);
    boolean existsByGttRuleId(String gttRuleId);
    long countByLiveTrueAndStatusIn(java.util.Collection<String> statuses);
    long countByLiveTrueAndNeedsReviewTrueAndStatusIn(java.util.Collection<String> statuses);
    boolean existsByUserIdAndLiveTrueAndStatusIn(String userId, Collection<String> statuses);
}
