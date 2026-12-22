package com.tradevision.repository;

import com.tradevision.model.StoredPriceDay;
import org.springframework.data.domain.Limit;
import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.List;

public interface StoredPriceDayRepository extends MongoRepository<StoredPriceDay, String> {
    List<StoredPriceDay> findByDayLessThanEqualOrderByDayDesc(String day, Limit limit);
    void deleteByDayLessThan(String day);
}
