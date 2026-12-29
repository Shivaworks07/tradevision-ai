package com.tradevision.integration;

import com.tradevision.config.IndexInitializer;
import com.tradevision.config.StartupState;
import com.tradevision.model.BrokerCredential;
import com.tradevision.model.StockBotAccount;
import com.tradevision.model.StockBotTrade;
import com.tradevision.model.TradeCallRecord;
import com.tradevision.repository.StockBotTradeRepository;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.IndexInfo;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The stock bot's indexes and its OPEN -> CLOSING claim against a real MongoDB (PLAT-01, SB-02):
 * the indexes the application relies on exist after startup, the one-account-per-user index
 * really refuses a duplicate, and among many concurrent claims on one trade exactly one wins.
 */
@Testcontainers(disabledWithoutDocker = true)
@ActiveProfiles("local")
@SpringBootTest
class StockBotIndexAndClaimIntegrationTest {

    @Container
    static MongoDBContainer mongo = new MongoDBContainer(DockerImageName.parse("mongo:7"));

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.mongodb.uri", mongo::getReplicaSetUrl);
    }

    @Autowired private MongoTemplate mongoTemplate;
    @Autowired private IndexInitializer indexInitializer;
    @Autowired private StartupState startupState;
    @Autowired private StockBotTradeRepository trades;

    private List<Document> keys(Class<?> type) {
        return mongoTemplate.indexOps(type).getIndexInfo().stream()
            .map(i -> {
                Document d = new Document();
                i.getIndexFields().forEach(f -> d.append(f.getKey(),
                    f.getDirection() == null ? 1 : f.getDirection().isAscending() ? 1 : -1));
                return d;
            })
            .toList();
    }

    @Test
    void theIndexesTheAppQueriesByExistAfterStartup() {
        indexInitializer.ensureCriticalIndexes();   // idempotent; also ran on ApplicationReadyEvent

        assertThat(startupState.isStockBotIndexesOk()).isTrue();
        IndexInfo unique = mongoTemplate.indexOps(StockBotAccount.class).getIndexInfo().stream()
            .filter(i -> i.getIndexFields().size() == 1 && "userId".equals(i.getIndexFields().get(0).getKey()))
            .findFirst().orElseThrow();
        assertThat(unique.isUnique()).isTrue();

        assertThat(keys(StockBotTrade.class)).contains(
            new Document("userId", 1).append("status", 1).append("closedAt", 1),
            new Document("userId", 1).append("openedAt", -1),
            new Document("status", 1), new Document("buyOrderId", 1), new Document("sellOrderId", 1),
            new Document("stopOrderId", 1), new Document("gttRuleId", 1));
        assertThat(keys(BrokerCredential.class)).contains(new Document("userId", 1));
        assertThat(keys(TradeCallRecord.class)).contains(
            new Document("userId", 1).append("calledAt", -1),
            new Document("userId", 1).append("symbol", 1).append("calledAt", -1));
        assertThat(mongoTemplate.indexOps("stock_bot_signin_by_user").getIndexInfo())
            .anySatisfy(i -> assertThat(i.getExpireAfter()).isPresent());
    }

    @Test
    void aSecondStockBotAccountForTheSameUserIsRefused() {
        indexInitializer.ensureCriticalIndexes();
        StockBotAccount first = new StockBotAccount();
        first.setUserId("dup-user");
        mongoTemplate.insert(first);
        StockBotAccount second = new StockBotAccount();
        second.setUserId("dup-user");
        assertThatThrownBy(() -> mongoTemplate.insert(second)).isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void onlyOneOfManyConcurrentExitClaimsWins() throws InterruptedException {
        StockBotTrade t = new StockBotTrade();
        t.setUserId("claim-user");
        t.setSymbol("SBIN");
        t.setStatus(StockBotTrade.OPEN);
        String id = trades.save(t).getId();

        int racers = 16;
        ExecutorService pool = Executors.newFixedThreadPool(racers);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger won = new AtomicInteger();
        for (int i = 0; i < racers; i++) {
            pool.submit(() -> {
                go.await();
                if (trades.transition(id, StockBotTrade.OPEN, StockBotTrade.CLOSING)) won.incrementAndGet();
                return null;
            });
        }
        go.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();

        assertThat(won.get()).isEqualTo(1);
        StockBotTrade after = trades.findById(id).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(StockBotTrade.CLOSING);
        assertThat(after.getStatusChangedAt()).isNotNull();
        assertThat(trades.transition(id, StockBotTrade.OPEN, StockBotTrade.CLOSING)).isFalse();
    }

    @Test
    void aSaveFromAnOutOfDateReadOrAnOlderRunIsRefused() {
        StockBotTrade t = new StockBotTrade();
        t.setUserId("fence-user");
        t.setSymbol("SBIN");
        t.getFills().add(new StockBotTrade.Fill("O1", StockBotTrade.Fill.BUY, 3, 800, false, java.time.Instant.now()));
        String id = trades.save(t).getId();
        // As saved before these fields existed.
        mongoTemplate.getCollection("stock_bot_trades").updateOne(new Document("_id", new org.bson.types.ObjectId(id)),
            new Document("$unset", new Document("rev", "").append("fence", "").append("pastGttRuleIds", "")));

        StockBotTrade first = trades.findById(id).orElseThrow();
        StockBotTrade second = trades.findById(id).orElseThrow();
        assertThat(first.getPastGttRuleIds()).isEmpty();
        first.setFence(5);
        first.setNote("first");
        assertThat(trades.saveFenced(first)).isTrue();
        assertThat(first.getRev()).isEqualTo(1);

        second.setFence(5);
        second.setNote("second");
        assertThat(trades.saveFenced(second)).as("read before the first save").isFalse();
        assertThat(second.getRev()).isZero();

        StockBotTrade older = trades.findById(id).orElseThrow();
        older.setFence(4);
        assertThat(trades.saveFenced(older)).as("an older run").isFalse();

        StockBotTrade read = trades.findById(id).orElseThrow();
        assertThat(read.getNote()).isEqualTo("first");
        assertThat(read.ownedByFills()).isEqualTo(3);
        assertThat(trades.transition(id, StockBotTrade.OPEN, StockBotTrade.CLOSING)).isTrue();
        assertThat(trades.saveFenced(read)).as("read before the claim").isFalse();
        assertThat(trades.findById(id).orElseThrow().getStatus()).isEqualTo(StockBotTrade.CLOSING);
        assertThat(mongoTemplate.count(new org.springframework.data.mongodb.core.query.Query(
            org.springframework.data.mongodb.core.query.Criteria.where("userId").is("fence-user")), StockBotTrade.class)).isEqualTo(1);
    }

    @Autowired private com.tradevision.repository.StockBotAccountRepository accounts;

    @Test
    void savingARunDoesNotUndoAKillSwitchPressedMeanwhile() {
        StockBotAccount a = new StockBotAccount();
        a.setUserId("halt-user");
        a.setBotEnabled(true);
        accounts.save(a);
        StockBotAccount run = accounts.findByUserId("halt-user").orElseThrow();

        StockBotAccount user = accounts.findByUserId("halt-user").orElseThrow();
        user.setBotEnabled(false);
        user.setHaltReason("Stop");
        accounts.save(user);
        run.setLastRunNote("Checked 100 stocks");
        run.setLastRunChecks(List.of(new StockBotAccount.RunCheck("INFO", "ok")));
        run.setDayLogDate("2026-12-23");
        run.setDayLog(List.of(new StockBotAccount.DayCheck("INFO", "ok", java.time.Instant.EPOCH, java.time.Instant.EPOCH, 1)));
        run.setMonthlyPickedOn("2026-12-22");
        run.setMonthlyBuyOn("2026-12-23");
        run.setMonthlyToBuy(List.of(new StockBotAccount.MonthlyPick("SBIN", "INE062A01020", 4)));
        accounts.saveRun(run);

        StockBotAccount after = accounts.findByUserId("halt-user").orElseThrow();
        assertThat(after.isBotEnabled()).isFalse();
        assertThat(after.getHaltReason()).isEqualTo("Stop");
        assertThat(after.getLastRunNote()).isEqualTo("Checked 100 stocks");
        assertThat(after.getLastRunChecks()).extracting(StockBotAccount.RunCheck::getText).containsExactly("ok");
        assertThat(after.getDayLogDate()).isEqualTo("2026-12-23");
        assertThat(after.getDayLog()).extracting(StockBotAccount.DayCheck::getRuns).containsExactly(1);
        assertThat(after.getMonthlyPickedOn()).isEqualTo("2026-12-22");
        assertThat(after.getMonthlyBuyOn()).isEqualTo("2026-12-23");
        assertThat(after.getMonthlyToBuy()).containsExactly(new StockBotAccount.MonthlyPick("SBIN", "INE062A01020", 4));

        after.setBotEnabled(true);
        accounts.save(after);
        accounts.pause(after.getId());
        assertThat(accounts.findByUserId("halt-user").orElseThrow().isBotEnabled()).isFalse();
    }

    @Autowired private com.tradevision.repository.StoredPriceDayRepository priceDays;

    @Test
    void theMonthlyPicksFindTheNewestStoredPricesAndCountTradingDays() {
        for (String day : List.of("2026-12-21", "2026-12-23", "2026-12-18", "2026-12-22")) {
            priceDays.save(new com.tradevision.model.StoredPriceDay(day, new byte[0]));
        }
        assertThat(priceDays.findFirstByOrderByDayDesc().orElseThrow().getDay()).isEqualTo("2026-12-23");
        assertThat(priceDays.countByDayGreaterThan("2026-12-18")).isEqualTo(3);
        assertThat(priceDays.countByDayGreaterThan("2026-12-23")).isZero();
    }
}
