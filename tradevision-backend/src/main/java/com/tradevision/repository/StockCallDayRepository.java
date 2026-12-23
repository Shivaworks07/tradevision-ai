package com.tradevision.repository;

import com.tradevision.model.StockCallDay;
import org.springframework.data.domain.Limit;
import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.List;

public interface StockCallDayRepository extends MongoRepository<StockCallDay, String> {
    List<StockCallDay> findAllByOrderByDayDesc(Limit limit);
}
