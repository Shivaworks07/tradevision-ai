package com.tradevision.service;

import com.tradevision.config.ShutdownState;
import com.tradevision.model.BrokerCredential;
import com.tradevision.model.BrokerMode;
import com.tradevision.model.Position;
import com.tradevision.model.User;
import com.tradevision.repository.BrokerCredentialRepository;
import com.tradevision.repository.PositionRepository;
import com.tradevision.repository.TradingIncidentRepository;
import com.tradevision.repository.UserRepository;
import com.tradevision.service.broker.PaperBrokerAdapter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.text.DecimalFormat;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/**
 * Emails each opted-in user a short morning summary of their connections: the trades closed the
 * previous day (IST), the totals so far and what is still open. It goes out once a day, from
 * 08:00 IST. The check runs every 30 minutes, so a server that was asleep or restarting at 08:00
 * still sends it once it is back, and a failed send is tried again on the next run.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DailySummaryService {

    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    static final LocalTime SEND_FROM = LocalTime.of(8, 0);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEE d MMM yyyy", Locale.ENGLISH);

    private final UserRepository userRepo;
    private final BrokerCredentialRepository credentialRepo;
    private final PositionRepository positionRepo;
    private final TradingIncidentRepository incidentRepo;
    private final EmailService emailService;
    private final MongoTemplate mongo;
    private final ShutdownState shutdownState;

    /** Replaced in tests. */
    Clock clock = Clock.systemUTC();

    @Scheduled(fixedDelay = 30 * 60_000, initialDelay = 120_000, scheduler = "maintenanceScheduler")
    public void sendDue() {
        if (shutdownState.isShuttingDown()) return;
        ZonedDateTime now = ZonedDateTime.now(clock).withZoneSameInstant(IST);
        if (now.toLocalTime().isBefore(SEND_FROM)) return;
        LocalDate today = now.toLocalDate();
        for (User user : userRepo.findByDailySummaryEmailTrueAndBlockedFalse()) {
            if (user.getEmail() == null || user.getEmail().isBlank() || today.equals(user.getDailySummarySentOn())) continue;
            if (!claim(user.getId(), today)) continue; // another instance, or an earlier run, has it
            boolean done;
            try {
                String body = compose(user, today.minusDays(1));
                done = body == null // nothing to report: no connection
                    || emailService.sendAlert(user.getEmail(), "Your TradeVision 360 results for " + DAY.format(today.minusDays(1)), body);
            } catch (Exception e) {
                log.warn("Daily summary for user {} failed: {}", user.getId(), e.getMessage());
                done = false;
            }
            if (!done) release(user.getId(), today, user.getDailySummarySentOn());
        }
    }

    /** Marks today's email as taken, atomically, so it can go out only once. */
    boolean claim(String userId, LocalDate today) {
        return mongo.updateFirst(
            new Query(Criteria.where("_id").is(userId).and("dailySummarySentOn").ne(today)),
            new Update().set("dailySummarySentOn", today), User.class).getModifiedCount() == 1;
    }

    /** Gives today's claim back after a failed send, so the next run tries again. */
    void release(String userId, LocalDate today, LocalDate previous) {
        mongo.updateFirst(
            new Query(Criteria.where("_id").is(userId).and("dailySummarySentOn").is(today)),
            new Update().set("dailySummarySentOn", previous), User.class);
    }

    /** The email text for one user and IST day, or null when they have no connection. */
    String compose(User user, LocalDate day) {
        List<BrokerCredential> credentials = credentialRepo.findByUserIdAndActiveTrue(user.getId());
        if (credentials.isEmpty()) return null;
        LocalDateTime from = serverTime(day), to = serverTime(day.plusDays(1));
        StringBuilder out = new StringBuilder("Hi ").append(user.getFirstName() == null ? "there" : user.getFirstName())
            .append(",\n\nHere is how your bot did on ").append(DAY.format(day)).append(" (IST).\n");
        for (BrokerCredential c : credentials) {
            List<Position> closed = positionRepo.findByUserIdAndCredentialIdAndStatusIn(
                user.getId(), c.getId(), TradingPerformanceService.CLOSED_STATUSES);
            int open = (int) positionRepo.countByUserIdAndCredentialIdAndStatusIn(
                user.getId(), c.getId(), TradingPerformanceService.OPEN_STATUSES);
            BigDecimal capital = c.getMode() == BrokerMode.PAPER ? PaperBrokerAdapter.STARTING_BALANCE_USDT : null;
            var total = TradingPerformanceService.summarize(c.getMode(), capital, closed, open);
            var thatDay = TradingPerformanceService.summarize(c.getMode(), capital, closed.stream()
                .filter(p -> p.getClosedAt() != null && !p.getClosedAt().isBefore(from) && p.getClosedAt().isBefore(to))
                .toList(), open);
            int incidents = incidentRepo.findByCredentialIdAndResolvedAtIsNullOrderByCreatedAtDesc(c.getId()).size();

            out.append("\n").append(c.getBroker()).append(" · ").append(c.getMode())
                .append(c.getKeyHint() == null ? "" : " · " + c.getKeyHint()).append("\n");
            out.append(thatDay.closedTrades() == 0 ? "  That day: no trades closed.\n"
                : String.format("  That day: %d trade%s closed (%d won, %d lost), net %s USDT.%n",
                    thatDay.closedTrades(), thatDay.closedTrades() == 1 ? "" : "s", thatDay.wins(), thatDay.losses(),
                    signed(thatDay.netPnl())));
            if (total.closedTrades() > 0) {
                out.append(String.format("  So far: %d trades, %s%% won, net %s USDT%s, worst fall %s USDT.%n",
                    total.closedTrades(), plain(BigDecimal.valueOf(total.winRatePct())), signed(total.netPnl()),
                    total.netReturnPct() == null ? "" : " (" + signed(BigDecimal.valueOf(total.netReturnPct())) + "%)",
                    (total.maxDrawdown().signum() > 0 ? "-" : "") + plain(total.maxDrawdown())));
            }
            out.append("  Open now: ").append(open).append(open == 1 ? " position.\n" : " positions.\n");
            if (incidents > 0) {
                out.append("  Needs attention: ").append(incidents).append(incidents == 1 ? " unresolved incident" : " unresolved incidents")
                    .append(" on the Positions page.\n");
            }
        }
        out.append("\nYou can turn this email off in Broker settings.\n");
        return out.toString();
    }

    private static LocalDateTime serverTime(LocalDate istDay) {
        return istDay.atStartOfDay(IST).withZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime();
    }

    private static String plain(BigDecimal v) {
        return new DecimalFormat("#,##0.00").format(v);
    }

    private static String signed(BigDecimal v) {
        return (v.signum() > 0 ? "+" : "") + plain(v);
    }
}
