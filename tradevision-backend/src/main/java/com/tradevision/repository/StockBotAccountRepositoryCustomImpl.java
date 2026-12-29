package com.tradevision.repository;

import com.tradevision.model.StockBotAccount;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

/** Spring Data picks this up as the implementation of {@link StockBotAccountRepositoryCustom}. */
public class StockBotAccountRepositoryCustomImpl implements StockBotAccountRepositoryCustom {

    private final MongoTemplate mongo;

    public StockBotAccountRepositoryCustomImpl(MongoTemplate mongo) { this.mongo = mongo; }

    @Override
    public void saveRun(StockBotAccount a) {
        mongo.updateFirst(byId(a.getId()), new Update()
            .set("lastRunAt", a.getLastRunAt())
            .set("lastRunNote", a.getLastRunNote())
            .set("lastRunChecks", a.getLastRunChecks())
            .set("dayLogDate", a.getDayLogDate())
            .set("dayLog", a.getDayLog())
            .set("lastScanAt", a.getLastScanAt())
            .set("lastIntradayScanAt", a.getLastIntradayScanAt())
            .set("monthlyPickedOn", a.getMonthlyPickedOn())
            .set("monthlyToBuy", a.getMonthlyToBuy())
            .set("monthlyBuyOn", a.getMonthlyBuyOn())
            .set("lastLoginAt", a.getLastLoginAt())
            .set("lastError", a.getLastError())
            .set("lastErrorAt", a.getLastErrorAt()), StockBotAccount.class);
    }

    @Override
    public void pause(String accountId) {
        mongo.updateFirst(byId(accountId), new Update().set("botEnabled", false), StockBotAccount.class);
    }

    private static Query byId(String id) { return Query.query(Criteria.where("_id").is(id)); }
}
