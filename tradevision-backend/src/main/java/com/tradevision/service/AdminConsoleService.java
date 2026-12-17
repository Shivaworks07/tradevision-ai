package com.tradevision.service;

import com.tradevision.dto.AdminUserDto;
import com.tradevision.dto.PageDto;
import com.tradevision.model.*;
import com.tradevision.repository.RiskProfileRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.lang.management.ManagementFactory;
import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Reads and account actions behind the admin screens. Never returns secrets, hashes or broker keys. */
@Slf4j
@Service
@RequiredArgsConstructor
public class AdminConsoleService {

    /** "Active now" means an API call within this many minutes. */
    static final int ACTIVE_MINUTES = 15;
    /** The most requests read for one performance report. */
    static final int MAX_SAMPLES = 50_000;
    private static final Pattern ID_SEGMENT =
        Pattern.compile("/(?:[0-9a-fA-F]{24}|[0-9a-fA-F]{8}-[0-9a-fA-F-]{27}|\\d+)(?=/|$)");

    private final MongoTemplate mongo;
    private final RiskProfileRepository riskProfiles;
    private final RiskProfileService riskProfileService;

    public record UserStats(long registered, long verified, long loggedIn, long activeNow, long activeToday, long blocked) {}
    public record UserRow(AdminUserDto user, boolean loggedIn, boolean activeNow, boolean blocked) {}
    public record Connection(String broker, String mode, boolean active, boolean autoTrade, boolean halted, String haltReason) {}
    public record UserDetail(UserRow account, String tradingPlatform, Set<String> favoriteStocks, Set<String> favoriteCryptos,
                             Set<String> favoriteForex, List<Connection> connections, long openPositions, long closedPositions,
                             long orders, long signals, long openIncidents, LocalDateTime lastSeen) {}
    public record EndpointStat(String method, String endpoint, long calls, long avgMs, long p95Ms, long maxMs, long errors) {}
    public record Performance(PageDto<EndpointStat> endpoints, long requests, long avgMs, long p95Ms, long errors, boolean truncated) {}
    public record ErrorRow(LocalDateTime at, String method, String endpoint, int status, long latencyMs, String user) {}
    public record IncidentRow(String id, String user, String symbol, String type, String severity, String message,
                              LocalDateTime createdAt, LocalDateTime resolvedAt, String resolution) {}
    public record ActionRow(LocalDateTime at, String admin, String action, String target, String detail) {}

    // ── Users ────────────────────────────────────────────────
    public UserStats userStats() {
        return new UserStats(
            mongo.count(new Query(), User.class),
            mongo.count(Query.query(Criteria.where("verified").is(true)), User.class),
            mongo.count(Query.query(loggedIn()), User.class),
            activeSince(LocalDateTime.now().minusMinutes(ACTIVE_MINUTES)).size(),
            activeSince(LocalDateTime.now().minusDays(1)).size(),
            mongo.count(Query.query(Criteria.where("blocked").is(true)), User.class));
    }

    /** filter: ALL, LOGGED_IN, ACTIVE, BLOCKED or ADMIN. */
    public PageDto<UserRow> users(String search, String filter, int page) {
        Set<String> active = activeSince(LocalDateTime.now().minusMinutes(ACTIVE_MINUTES));
        List<Criteria> all = new ArrayList<>();
        switch (filter == null ? "ALL" : filter) {
            case "LOGGED_IN" -> all.add(loggedIn());
            case "ACTIVE" -> all.add(Criteria.where("id").in(active));
            case "BLOCKED" -> all.add(Criteria.where("blocked").is(true));
            case "ADMIN" -> all.add(Criteria.where("role").is("ADMIN"));
            default -> { }
        }
        if (search != null && !search.isBlank()) {
            Pattern p = Pattern.compile(Pattern.quote(search.trim()), Pattern.CASE_INSENSITIVE);
            all.add(new Criteria().orOperator(Criteria.where("email").regex(p), Criteria.where("mobile").regex(p),
                Criteria.where("firstName").regex(p), Criteria.where("lastName").regex(p)));
        }
        Query query = all.isEmpty() ? new Query() : Query.query(new Criteria().andOperator(all));
        return page(query, User.class, "createdAt", page, u -> row(u, active));
    }

    public UserDetail user(String id) {
        User u = require(id);
        List<Connection> connections = mongo.find(Query.query(Criteria.where("userId").is(id)), BrokerCredential.class).stream()
            .map(c -> {
                RiskProfile p = riskProfiles.findByCredentialId(c.getId()).orElse(null);
                return new Connection(String.valueOf(c.getBroker()), String.valueOf(c.getMode()), c.isActive(),
                    p != null && p.isAutoTradeEnabled(), p != null && p.isTradingHalted(), p == null ? null : p.getHaltReason());
            }).toList();
        ApiMetric latest = mongo.findOne(Query.query(Criteria.where("userId").is(id))
            .with(Sort.by(Sort.Direction.DESC, "recordedAt")).limit(1), ApiMetric.class);
        return new UserDetail(row(u, activeSince(LocalDateTime.now().minusMinutes(ACTIVE_MINUTES))), u.getTradingPlatform(),
            u.getFavoriteStocks(), u.getFavoriteCryptos(), u.getFavoriteForex(), connections,
            countFor(id, Position.class, Criteria.where("status").is("OPEN")),
            countFor(id, Position.class, Criteria.where("status").is("CLOSED")),
            countFor(id, Order.class, null), countFor(id, TradeCallRecord.class, null),
            countFor(id, TradingIncident.class, Criteria.where("resolvedAt").is(null)),
            latest == null ? null : latest.getRecordedAt());
    }

    public void signOut(String adminId, String id) {
        User u = require(id);
        endSessions(u);
        mongo.save(u);
        record(adminId, "SIGN_OUT", id, null);
    }

    /** Blocking signs the person out and halts their automated trading. Open positions stay protected and monitored. */
    public void setBlocked(String adminId, String id, boolean blocked) {
        User u = require(id);
        if (blocked && (id.equals(adminId) || "ADMIN".equals(u.getRole()))) {
            throw new IllegalStateException("Admin accounts cannot be blocked. Remove the admin role first.");
        }
        u.setBlocked(blocked);
        if (blocked) endSessions(u);
        mongo.save(u);
        List<String> notHalted = new ArrayList<>();
        if (blocked) {
            for (BrokerCredential c : mongo.find(Query.query(Criteria.where("userId").is(id)), BrokerCredential.class)) {
                if (riskProfiles.findByCredentialId(c.getId()).isEmpty()) continue;
                try {
                    riskProfileService.halt(id, c.getId(), "Account blocked by an administrator");
                } catch (Exception e) {
                    log.error("Could not halt trading for blocked user {} connection {}: {}", id, c.getId(), e.getMessage());
                    notHalted.add(String.valueOf(c.getMode()));
                }
            }
        }
        record(adminId, blocked ? "BLOCK" : "UNBLOCK", id, notHalted.isEmpty() ? null : "Trading not halted: " + notHalted);
        if (!notHalted.isEmpty()) {
            throw new IllegalStateException("Blocked, but trading could NOT be halted on: " + String.join(", ", notHalted));
        }
    }

    // ── API performance (metrics are kept for 7 days) ────────
    public Performance performance(int hours, String sort, int page) {
        Query query = Query.query(Criteria.where("recordedAt").gt(LocalDateTime.now().minusHours(Math.clamp(hours, 1, 168))))
            .with(Sort.by(Sort.Direction.DESC, "recordedAt")).limit(MAX_SAMPLES);
        query.fields().include("endpoint", "method", "latencyMs", "error");
        List<ApiMetric> samples = mongo.find(query, ApiMetric.class);

        List<EndpointStat> stats = samples.stream()
            .collect(Collectors.groupingBy(m -> m.getMethod() + " " + ID_SEGMENT.matcher(m.getEndpoint()).replaceAll("/{id}")))
            .entrySet().stream().map(e -> {
                String[] key = e.getKey().split(" ", 2);
                long[] times = sortedTimes(e.getValue());
                return new EndpointStat(key[0], key[1], times.length, average(times), p95(times), times[times.length - 1],
                    e.getValue().stream().filter(ApiMetric::isError).count());
            })
            .sorted(Comparator.<EndpointStat>comparingLong(s -> switch (sort == null ? "p95" : sort) {
                case "calls" -> s.calls();
                case "errors" -> s.errors();
                default -> s.p95Ms();
            }).reversed().thenComparing(EndpointStat::endpoint))
            .toList();

        int from = Math.min(Math.max(0, page) * PageDto.SIZE, stats.size());
        long[] times = sortedTimes(samples);
        return new Performance(
            new PageDto<>(stats.subList(from, Math.min(from + PageDto.SIZE, stats.size())), Math.max(0, page), PageDto.SIZE, stats.size()),
            times.length, average(times), p95(times), samples.stream().filter(ApiMetric::isError).count(),
            samples.size() == MAX_SAMPLES);
    }

    public PageDto<ErrorRow> errors(int page) {
        Map<String, String> names = new HashMap<>();
        return page(Query.query(Criteria.where("error").is(true)), ApiMetric.class, "recordedAt", page,
            m -> new ErrorRow(m.getRecordedAt(), m.getMethod(), m.getEndpoint(), m.getStatusCode(), m.getLatencyMs(),
                name(m.getUserId(), names)));
    }

    // ── Incidents, admin actions, system ─────────────────────
    public PageDto<IncidentRow> incidents(boolean openOnly, int page) {
        Map<String, String> names = new HashMap<>();
        Query query = openOnly ? Query.query(Criteria.where("resolvedAt").is(null)) : new Query();
        return page(query, TradingIncident.class, "createdAt", page,
            i -> new IncidentRow(i.getId(), name(i.getUserId(), names), i.getSymbol(), i.getType(), i.getSeverity(), i.getMessage(),
                i.getCreatedAt(), i.getResolvedAt(), i.getResolution()));
    }

    public PageDto<ActionRow> actions(int page) {
        Map<String, String> names = new HashMap<>();
        return page(new Query(), AdminAction.class, "at", page,
            a -> new ActionRow(a.getAt(), name(a.getAdminId(), names), a.getAction(), name(a.getTargetUserId(), names), a.getDetail()));
    }

    public Map<String, Object> system() {
        Runtime runtime = Runtime.getRuntime();
        Map<String, Object> out = new LinkedHashMap<>();
        boolean database;
        try {
            mongo.executeCommand("{ ping: 1 }");
            database = true;
        } catch (Exception e) {
            database = false;
        }
        out.put("databaseUp", database);
        out.put("uptimeSeconds", ManagementFactory.getRuntimeMXBean().getUptime() / 1000);
        out.put("memoryUsedMb", (runtime.totalMemory() - runtime.freeMemory()) / 1_048_576);
        out.put("memoryMaxMb", runtime.maxMemory() / 1_048_576);
        out.put("openPositions", mongo.count(Query.query(Criteria.where("status").is("OPEN")), Position.class));
        out.put("autoTradeConnections", mongo.count(Query.query(Criteria.where("autoTradeEnabled").is(true)), RiskProfile.class));
        out.put("haltedConnections", mongo.count(Query.query(Criteria.where("tradingHalted").is(true)), RiskProfile.class));
        out.put("liveConnections", mongo.count(Query.query(Criteria.where("mode").is(BrokerMode.LIVE).and("active").is(true)), BrokerCredential.class));
        out.put("openIncidents", mongo.count(Query.query(Criteria.where("resolvedAt").is(null)), TradingIncident.class));
        return out;
    }

    // ── Helpers ──────────────────────────────────────────────
    private <E, R> PageDto<R> page(Query query, Class<E> type, String newestBy, int page, java.util.function.Function<E, R> map) {
        int p = Math.max(0, page);
        long total = mongo.count(query, type);
        query.with(Sort.by(Sort.Direction.DESC, newestBy)).skip((long) p * PageDto.SIZE).limit(PageDto.SIZE);
        return new PageDto<>(mongo.find(query, type).stream().map(map).toList(), p, PageDto.SIZE, total);
    }

    private static Criteria loggedIn() {
        return Criteria.where("refreshTokenHash").ne(null).and("refreshTokenExpiry").gt(LocalDateTime.now());
    }

    private Set<String> activeSince(LocalDateTime since) {
        return new HashSet<>(mongo.findDistinct(Query.query(Criteria.where("recordedAt").gt(since).and("userId").ne(null)),
            "userId", ApiMetric.class, String.class));
    }

    private UserRow row(User u, Set<String> active) {
        boolean signedIn = u.getRefreshTokenHash() != null && u.getRefreshTokenExpiry() != null
            && u.getRefreshTokenExpiry().isAfter(LocalDateTime.now());
        return new UserRow(AdminUserDto.from(u), signedIn, active.contains(u.getId()), u.isBlocked());
    }

    private long countFor(String userId, Class<?> type, Criteria extra) {
        Query q = Query.query(Criteria.where("userId").is(userId));
        if (extra != null) q.addCriteria(extra);
        return mongo.count(q, type);
    }

    private User require(String id) {
        User u = mongo.findById(id, User.class);
        if (u == null) throw new IllegalArgumentException("User not found.");
        return u;
    }

    private static void endSessions(User u) {
        u.setTokenVersion(u.getTokenVersion() + 1);
        u.setRefreshTokenHash(null);
        u.setRefreshTokenExpiry(null);
    }

    private void record(String adminId, String action, String targetUserId, String detail) {
        AdminAction a = new AdminAction();
        a.setAdminId(adminId);
        a.setAction(action);
        a.setTargetUserId(targetUserId);
        a.setDetail(detail);
        mongo.save(a);
    }

    private String name(String userId, Map<String, String> cache) {
        if (userId == null) return null;
        return cache.computeIfAbsent(userId, id -> {
            User u = mongo.findById(id, User.class);
            if (u == null) return id;
            return u.getEmail() != null ? u.getEmail() : u.getMobile() != null ? u.getMobile() : id;
        });
    }

    private static long[] sortedTimes(List<ApiMetric> metrics) {
        return metrics.stream().mapToLong(ApiMetric::getLatencyMs).sorted().toArray();
    }

    private static long average(long[] times) {
        return times.length == 0 ? 0 : Math.round(Arrays.stream(times).average().orElse(0));
    }

    private static long p95(long[] sorted) {
        return sorted.length == 0 ? 0 : sorted[(int) Math.ceil(sorted.length * 0.95) - 1];
    }
}
