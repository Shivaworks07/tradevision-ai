package com.tradevision.repository;

import com.tradevision.model.PriceAlert;
import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.List;
import java.util.Optional;

public interface PriceAlertRepository extends MongoRepository<PriceAlert, String> {
    List<PriceAlert> findByActiveTrue();
    List<PriceAlert> findTop100ByUserIdOrderByCreatedAtDesc(String userId);
    long countByUserIdAndActiveTrue(String userId);
    Optional<PriceAlert> findByIdAndUserId(String id, String userId);
}
