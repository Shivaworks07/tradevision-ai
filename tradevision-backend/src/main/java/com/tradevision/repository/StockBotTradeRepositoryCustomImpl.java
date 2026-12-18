package com.tradevision.repository;

import com.tradevision.model.StockBotTrade;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

/** Spring Data picks this up as the implementation of {@link StockBotTradeRepositoryCustom}. */
public class StockBotTradeRepositoryCustomImpl implements StockBotTradeRepositoryCustom {

    private final MongoTemplate mongo;

    public StockBotTradeRepositoryCustomImpl(MongoTemplate mongo) { this.mongo = mongo; }

    @Override
    public boolean transition(String tradeId, String from, String to) {
        return mongo.updateFirst(
            Query.query(Criteria.where("_id").is(tradeId).and("status").is(from)),
            new Update().set("status", to).set("statusChangedAt", java.time.Instant.now()),
            StockBotTrade.class).getModifiedCount() == 1;
    }
}
