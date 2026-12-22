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
            new Update().set("status", to).set("statusChangedAt", java.time.Instant.now()).inc("rev", 1),
            StockBotTrade.class).getModifiedCount() == 1;
    }

    @Override
    public boolean saveFenced(StockBotTrade trade) {
        long read = trade.getRev();
        // Trades saved before these fields existed have neither: that counts as 0.
        Criteria unchanged = Criteria.where("_id").is(trade.getId()).and("fence").not().gt(trade.getFence());
        if (read == 0) unchanged.and("rev").in(0L, null); else unchanged.and("rev").is(read);
        trade.setRev(read + 1);
        boolean saved = false;
        try {
            saved = mongo.findAndReplace(Query.query(unchanged), trade) != null;
            return saved;
        } finally {
            if (!saved) trade.setRev(read);
        }
    }
}
