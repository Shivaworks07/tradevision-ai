package com.tradevision.repository;

import com.tradevision.model.StockBotAccount;
import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.List;
import java.util.Optional;

public interface StockBotAccountRepository extends MongoRepository<StockBotAccount, String>, StockBotAccountRepositoryCustom {
    Optional<StockBotAccount> findByUserId(String userId);
    List<StockBotAccount> findByBotEnabledTrue();
    long countByBotEnabledFalseAndHaltedAtNotNull();
}
