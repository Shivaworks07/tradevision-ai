package com.tradevision.service;

import com.tradevision.model.Order;
import com.tradevision.model.OrderStatus;
import com.tradevision.repository.OrderRepository;
import com.tradevision.service.broker.dto.OcoOrderResult;
import com.tradevision.service.broker.dto.OrderResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Verifies the OMS's order state-transition machine, which every later piece
 * (fill ledger, position ledger, latency tracking) depends on being correct.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class OrderServiceTest {

    @Mock OrderRepository orderRepo;
    // OrderService raises a critical incident for orders stuck in SUBMITTING.
    @Mock IncidentService incidentService;
    // Every status transition goes through a real conditional database update.
    @Mock org.springframework.data.mongodb.core.MongoTemplate mongoTemplate;
    // Every transition and create() records a real event. Unstubbed calls to save() safely
    // return null by default (an object-returning Mockito default), which is fine here since
    // neither create() nor transition() ever reads that return value -- unlike the
    // MongoTemplate/UpdateResult case, no default stub is needed for existing tests to keep
    // passing.
    @Mock com.tradevision.repository.TradeEventRepository tradeEventRepo;
    @Mock com.tradevision.config.ShutdownState shutdownState;
    // recoverStuckSubmittingOrders queries the broker to resolve stuck orders.
    @Mock com.tradevision.repository.BrokerCredentialRepository credentialRepo;
    @Mock BrokerCredentialService credentialService;
    @Mock com.tradevision.service.broker.BrokerAdapter adapter;
    @Mock com.tradevision.repository.ExecutionContextRepository executionContextRepo;
    @Mock PositionSlotReservationService slotReservationService;
    @Mock ExposureReservationService exposureReservationService;
    @InjectMocks OrderService service;

    @BeforeEach
    void setup() {
        when(orderRepo.save(any())).thenAnswer(i -> i.getArguments()[0]);
        // A realistic "the conditional update succeeded" default -- same pattern as this
        // codebase's other @BeforeEach defaults elsewhere (RealizedPnlService, PositionLedgerService,
        // etc.) -- an unstubbed updateFirst() would otherwise return null (Mockito's default for
        // an object return type), NPEing every existing test that reaches ANY state transition,
        // which is effectively every test in this file. A test that wants to exercise the
        // lost-race path overrides this explicitly.
        when(mongoTemplate.updateFirst(any(), any(org.springframework.data.mongodb.core.query.Update.class), eq(com.tradevision.model.Order.class)))
            .thenReturn(com.mongodb.client.result.UpdateResult.acknowledged(1, 1L, null));
    }

    private Order newOrder() {
        Order o = service.create("user1", "cred1", "pos1", "sig1", "BTCUSDT", "BUY", "MARKET",
            BigDecimal.valueOf(1.0), BigDecimal.valueOf(100), "test-client-order-id-1");
        return o;
    }

    // ── Happy path ──────────────────────────────────────────────

    @Test
    @DisplayName("create: starts in CREATED with the requested fields recorded and remainingQuantity equal to requestedQuantity")
    void create_startsInCreatedState() {
        Order o = newOrder();
        assertThat(o.getStatus()).isEqualTo(OrderStatus.CREATED);
        assertThat(o.getRequestedQuantity()).isEqualByComparingTo("1.0");
        assertThat(o.getRemainingQuantity()).isEqualByComparingTo("1.0");
        assertThat(o.getFilledQuantity()).isEqualByComparingTo("0");
        assertThat(o.getClientOrderId()).isNotBlank();
    }

    @Test
    @DisplayName("full happy path: CREATED -> RISK_ACCEPTED -> SUBMITTING -> FILLED, with every timestamp populated along the way")
    void fullHappyPath_reachesFilled() {
        Order o = newOrder();
        service.markRiskAccepted(o);
        assertThat(o.getStatus()).isEqualTo(OrderStatus.RISK_ACCEPTED);
        assertThat(o.getRiskAcceptedAt()).isNotNull();

        service.markSubmitting(o);
        assertThat(o.getStatus()).isEqualTo(OrderStatus.SUBMITTING);
        assertThat(o.getSubmitStartedAt()).isNotNull();

        OrderResult filled = new OrderResult(true, "b1", o.getClientOrderId(), "FILLED",
            BigDecimal.valueOf(1.0), BigDecimal.valueOf(100.5), "{}", null, List.of());
        service.recordBrokerResult(o, filled);

        assertThat(o.getStatus()).isEqualTo(OrderStatus.FILLED);
        assertThat(o.getFilledQuantity()).isEqualByComparingTo("1.0");
        assertThat(o.getAverageFillPrice()).isEqualByComparingTo("100.5");
        assertThat(o.getBrokerOrderId()).isEqualTo("b1");
        assertThat(o.getBrokerAckAt()).isNotNull();
        assertThat(o.getFirstFillAt()).isNotNull();
        assertThat(o.getFilledAt()).isNotNull();
    }

    @Test
    @DisplayName("recordBrokerResult: a partial fill transitions to PARTIALLY_FILLED, not FILLED, with the correct remaining quantity")
    void partialFill_transitionsToPartiallyFilled() {
        Order o = newOrder();
        service.markRiskAccepted(o);
        service.markSubmitting(o);

        OrderResult partial = new OrderResult(true, "b1", o.getClientOrderId(), "PARTIALLY_FILLED",
            BigDecimal.valueOf(0.4), BigDecimal.valueOf(100), "{}", null, List.of());
        service.recordBrokerResult(o, partial);

        assertThat(o.getStatus()).isEqualTo(OrderStatus.PARTIALLY_FILLED);
        assertThat(o.getFilledQuantity()).isEqualByComparingTo("0.4");
        assertThat(o.getRemainingQuantity()).isEqualByComparingTo("0.6");
        assertThat(o.getFilledAt()).isNull(); // not fully filled — this must stay unset
    }

    @Test
    @DisplayName("recordBrokerResult: success=true but no confirmed executed quantity is ACKNOWLEDGED, never fabricated as FILLED — the 'phantom position' guard")
    void successWithNoConfirmedQuantity_isAcknowledgedNotFilled() {
        Order o = newOrder();
        service.markRiskAccepted(o);
        service.markSubmitting(o);

        OrderResult ambiguous = new OrderResult(true, "b1", o.getClientOrderId(), "NEW",
            null, null, "{}", null, List.of());
        service.recordBrokerResult(o, ambiguous);

        assertThat(o.getStatus()).isEqualTo(OrderStatus.ACKNOWLEDGED);
        assertThat(o.getFilledQuantity()).isEqualByComparingTo("0");
    }

    // ── EXPIRED/EXPIRED_IN_MATCH classification ──────────

    /**
     * A broker-confirmed terminal status of EXPIRED or EXPIRED_IN_MATCH must always
     * map to the OMS's own terminal OrderStatus.EXPIRED regardless of executed quantity,
     * with whatever quantity genuinely filled before expiry still recorded rather than
     * lost. NEW/PARTIALLY_FILLED/FILLED are unaffected and classify as before.
     */
    @Test
    @DisplayName("recordBrokerResult: broker status EXPIRED with zero fill -> terminal EXPIRED, not ACKNOWLEDGED")
    void expiredWithZeroFill_movesToTerminalExpired() {
        Order o = newOrder();
        service.markRiskAccepted(o);
        service.markSubmitting(o);

        OrderResult expired = new OrderResult(true, "b1", o.getClientOrderId(), "EXPIRED",
            BigDecimal.ZERO, null, "{}", null, List.of());
        service.recordBrokerResult(o, expired);

        assertThat(o.getStatus()).isEqualTo(OrderStatus.EXPIRED);
        assertThat(o.getFilledQuantity()).isEqualByComparingTo("0");
        assertThat(o.getRemainingQuantity()).isEqualByComparingTo(o.getRequestedQuantity());
        assertThat(o.getFilledAt()).isNull();
        assertThat(o.getFirstFillAt()).isNull();
    }

    @Test
    @DisplayName("recordBrokerResult: broker status EXPIRED with null executedQty -> terminal EXPIRED, treated as zero fill")
    void expiredWithNullExecutedQty_movesToTerminalExpired() {
        Order o = newOrder();
        service.markRiskAccepted(o);
        service.markSubmitting(o);

        OrderResult expired = new OrderResult(true, "b1", o.getClientOrderId(), "EXPIRED",
            null, null, "{}", null, List.of());
        service.recordBrokerResult(o, expired);

        assertThat(o.getStatus()).isEqualTo(OrderStatus.EXPIRED);
        assertThat(o.getFilledQuantity()).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("recordBrokerResult: broker status EXPIRED_IN_MATCH with a genuine partial fill -> terminal EXPIRED, not stuck at PARTIALLY_FILLED, fill quantity still recorded")
    void expiredInMatchWithPartialFill_movesToTerminalExpiredWithFillRecorded() {
        Order o = newOrder(); // requestedQuantity = 1.0 (see newOrder())
        service.markRiskAccepted(o);
        service.markSubmitting(o);

        OrderResult expiredInMatch = new OrderResult(true, "b1", o.getClientOrderId(), "EXPIRED_IN_MATCH",
            BigDecimal.valueOf(0.3), BigDecimal.valueOf(100), "{}", null, List.of());
        service.recordBrokerResult(o, expiredInMatch);

        assertThat(o.getStatus()).isEqualTo(OrderStatus.EXPIRED);
        assertThat(o.getFilledQuantity()).isEqualByComparingTo("0.3");
        assertThat(o.getRemainingQuantity()).isEqualByComparingTo("0.7");
        assertThat(o.getAverageFillPrice()).isEqualByComparingTo("100");
        assertThat(o.getFirstFillAt()).isNotNull();
        // Genuinely terminal -- an expired order never reaches FILLED, however much filled
        // before expiry.
        assertThat(o.getFilledAt()).isNull();
    }

    @Test
    @DisplayName("recordBrokerResult: EXPIRED is a legal direct transition from SUBMITTING -- the broker's very first, synchronous placement response can already report it, with no intermediate ACKNOWLEDGED state ever having existed")
    void expired_legalDirectlyFromSubmitting() {
        Order o = newOrder();
        service.markRiskAccepted(o);
        service.markSubmitting(o);
        assertThat(o.getStatus()).isEqualTo(OrderStatus.SUBMITTING);

        OrderResult expired = new OrderResult(true, "b1", o.getClientOrderId(), "EXPIRED",
            BigDecimal.ZERO, null, "{}", null, List.of());

        // Must not throw IllegalStateException ("SUBMITTING -> EXPIRED is not a legal transition").
        service.recordBrokerResult(o, expired);

        assertThat(o.getStatus()).isEqualTo(OrderStatus.EXPIRED);
    }

    @Test
    @DisplayName("recordBrokerResult: broker status FILLED still reaches FILLED with filledAt set")
    void filledStatus_stillReachesFilled_unaffectedByExpiredFix() {
        Order o = newOrder();
        service.markRiskAccepted(o);
        service.markSubmitting(o);

        OrderResult filled = new OrderResult(true, "b1", o.getClientOrderId(), "FILLED",
            BigDecimal.valueOf(1.0), BigDecimal.valueOf(100), "{}", null, List.of());
        service.recordBrokerResult(o, filled);

        assertThat(o.getStatus()).isEqualTo(OrderStatus.FILLED);
        assertThat(o.getFilledAt()).isNotNull();
    }

    @Test
    @DisplayName("recordBrokerResult: broker status NEW with zero fill stays ACKNOWLEDGED, not EXPIRED")
    void newStatus_stillAcknowledged_unaffectedByExpiredFix() {
        Order o = newOrder();
        service.markRiskAccepted(o);
        service.markSubmitting(o);

        OrderResult ack = new OrderResult(true, "b1", o.getClientOrderId(), "NEW",
            BigDecimal.ZERO, null, "{}", null, List.of());
        service.recordBrokerResult(o, ack);

        assertThat(o.getStatus()).isEqualTo(OrderStatus.ACKNOWLEDGED);
    }

    @Test
    @DisplayName("recordBrokerResult: broker status PARTIALLY_FILLED stays PARTIALLY_FILLED, not EXPIRED (more fills may genuinely still arrive)")
    void partiallyFilledStatus_stillPartiallyFilled_unaffectedByExpiredFix() {
        Order o = newOrder();
        service.markRiskAccepted(o);
        service.markSubmitting(o);

        OrderResult partial = new OrderResult(true, "b1", o.getClientOrderId(), "PARTIALLY_FILLED",
            BigDecimal.valueOf(0.4), BigDecimal.valueOf(100), "{}", null, List.of());
        service.recordBrokerResult(o, partial);

        assertThat(o.getStatus()).isEqualTo(OrderStatus.PARTIALLY_FILLED);
    }

    // ── UNKNOWN handling ──────────────────────────────────────────

    @Test
    @DisplayName("recordBrokerResult: status=UNKNOWN moves to UNKNOWN regardless of the success flag — never silently folded into REJECTED or FILLED")
    void statusUnknown_movesToUnknownRegardlessOfSuccessFlag() {
        Order o = newOrder();
        service.markRiskAccepted(o);
        service.markSubmitting(o);

        OrderResult unknown = new OrderResult(false, null, o.getClientOrderId(), "UNKNOWN",
            null, null, null, "connection timeout", List.of());
        service.recordBrokerResult(o, unknown);

        assertThat(o.getStatus()).isEqualTo(OrderStatus.UNKNOWN);
        assertThat(o.getFailureReason()).isEqualTo("connection timeout");
    }

    @Test
    @DisplayName("recoverUnknown: verification itself failed — moves to RECONCILIATION_REQUIRED, not another automated retry")
    void recoverUnknown_verificationFailed_reconciliationRequired() {
        Order o = newOrder();
        service.markRiskAccepted(o);
        service.markSubmitting(o);
        service.markUnknown(o, "connection timeout");

        service.recoverUnknown(o, null, false);

        assertThat(o.getStatus()).isEqualTo(OrderStatus.RECONCILIATION_REQUIRED);
    }

    @Test
    @DisplayName("recoverUnknown: broker positively confirms the order never existed — safe to treat as REJECTED")
    void recoverUnknown_brokerConfirmsNeverExisted_rejected() {
        Order o = newOrder();
        service.markRiskAccepted(o);
        service.markSubmitting(o);
        service.markUnknown(o, "connection timeout");

        service.recoverUnknown(o, null, true);

        assertThat(o.getStatus()).isEqualTo(OrderStatus.REJECTED);
    }

    @Test
    @DisplayName("recoverUnknown: broker confirms the order actually filled — routes through the normal interpretation, ending in FILLED")
    void recoverUnknown_brokerConfirmsFilled_routesToFilled() {
        Order o = newOrder();
        service.markRiskAccepted(o);
        service.markSubmitting(o);
        service.markUnknown(o, "connection timeout");

        OrderResult recovered = new OrderResult(true, "b1", o.getClientOrderId(), "FILLED",
            BigDecimal.valueOf(1.0), BigDecimal.valueOf(100), "{}", null, List.of());
        service.recoverUnknown(o, recovered, true);

        assertThat(o.getStatus()).isEqualTo(OrderStatus.FILLED);
        assertThat(o.getFilledQuantity()).isEqualByComparingTo("1.0");
    }

    // ── Unresolved entry orders are re-checked (TV-01) ──

    private Order unresolvedEntry(OrderStatus status, int ageMinutes) {
        Order o = newOrder();
        o.setStatus(status);
        o.setCreatedAt(java.time.LocalDateTime.now().minusMinutes(ageMinutes));
        when(orderRepo.findByStatusAndCreatedAtBefore(org.mockito.ArgumentMatchers.eq(status), any())).thenReturn(List.of(o));
        var credential = new com.tradevision.model.BrokerCredential();
        credential.setId("cred1");
        credential.setActive(true);
        when(credentialRepo.findById("cred1")).thenReturn(java.util.Optional.of(credential));
        when(credentialService.adapterForCredential(credential)).thenReturn(adapter);
        return o;
    }

    private void brokerLookupReturns(String status, double executedQty) {
        when(adapter.getOrderStatusByClientOrderId(any(), any(), any(), any(), any())).thenReturn(
            new com.tradevision.service.broker.dto.OrderStatusInfo(status, BigDecimal.valueOf(executedQty),
                BigDecimal.valueOf(100), "{\"orderId\":\"b1\"}"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = OrderStatus.class, names = {"UNKNOWN", "RECONCILIATION_REQUIRED"})
    @DisplayName("recoverUnresolvedEntryOrders: an order that did fill is moved to FILLED with its broker order id")
    void recoverUnresolved_filled(OrderStatus status) {
        Order o = unresolvedEntry(status, 2);
        brokerLookupReturns("FILLED", 1.0);

        service.recoverUnresolvedEntryOrders();

        assertThat(o.getStatus()).isEqualTo(OrderStatus.FILLED);
        assertThat(o.getBrokerOrderId()).isEqualTo("b1");
    }

    @Test
    @DisplayName("recoverUnresolvedEntryOrders: a failed lookup leaves the order as it was, to be retried")
    void recoverUnresolved_lookupFails_unchanged() {
        Order o = unresolvedEntry(OrderStatus.UNKNOWN, 2);
        when(adapter.getOrderStatusByClientOrderId(any(), any(), any(), any(), any())).thenThrow(new RuntimeException("timeout"));

        service.recoverUnresolvedEntryOrders();

        assertThat(o.getStatus()).isEqualTo(OrderStatus.UNKNOWN);
    }

    @Test
    @DisplayName("recoverUnresolvedEntryOrders: \"does not exist\" is only believed once the order is over 5 minutes old")
    void recoverUnresolved_absent_waitsForGracePeriod() {
        when(adapter.getOrderStatusByClientOrderId(any(), any(), any(), any(), any()))
            .thenThrow(new RuntimeException("Binance error -2013: Order does not exist."));

        Order young = unresolvedEntry(OrderStatus.UNKNOWN, 2);
        service.recoverUnresolvedEntryOrders();
        assertThat(young.getStatus()).isEqualTo(OrderStatus.UNKNOWN);

        Order old = unresolvedEntry(OrderStatus.RECONCILIATION_REQUIRED, 6);
        service.recoverUnresolvedEntryOrders();
        assertThat(old.getStatus()).isEqualTo(OrderStatus.REJECTED);
    }

    @Test
    @DisplayName("recoverUnresolvedEntryOrders: a stuck stop/target pair is looked up as an order list")
    void recoverUnresolved_exitOrderList() {
        Order o = unresolvedEntry(OrderStatus.UNKNOWN, 2);
        o.setOrderRole("OCO_EXIT");
        o.setSide("SELL");
        when(adapter.getOcoStatusByClientOrderId(any(), any(), any(), any())).thenReturn(
            new com.tradevision.service.broker.dto.OcoStatusInfo("list-9", "EXECUTING", List.of(), "{}"));

        service.recoverUnresolvedEntryOrders();

        assertThat(o.getStatus()).isEqualTo(OrderStatus.ACKNOWLEDGED);
        assertThat(o.getBrokerOrderId()).isEqualTo("list-9");
    }

    @Test
    @DisplayName("recoverUnresolvedEntryOrders: a stuck sell is recovered too")
    void recoverUnresolved_sellOrder() {
        Order o = unresolvedEntry(OrderStatus.UNKNOWN, 2);
        o.setSide("SELL");
        brokerLookupReturns("FILLED", 1.0);

        service.recoverUnresolvedEntryOrders();

        assertThat(o.getStatus()).isEqualTo(OrderStatus.FILLED);
    }

    @Test
    @DisplayName("an unknown buy that turns out never to have existed gives back its slot and exposure")
    void recoverUnresolved_rejectedBuy_releasesReservations() {
        Order o = unresolvedEntry(OrderStatus.UNKNOWN, 6);
        o.setSide("BUY");
        when(adapter.getOrderStatusByClientOrderId(any(), any(), any(), any(), any()))
            .thenThrow(new RuntimeException("Binance error -2013: Order does not exist."));
        var context = new com.tradevision.model.ExecutionContext();
        context.setSlotReservationId("slot-1");
        context.setExposureReservationId("exp-1");
        when(executionContextRepo.findByClientOrderId(o.getClientOrderId())).thenReturn(List.of(context));

        service.recoverUnresolvedEntryOrders();

        org.mockito.Mockito.verify(slotReservationService).release("slot-1");
        org.mockito.Mockito.verify(exposureReservationService).release("exp-1");
    }

    // ── Rejection ─────────────────────────────────────────────────

    @Test
    @DisplayName("recordBrokerResult: a confirmed broker rejection (success=false, status != UNKNOWN) moves to REJECTED")
    void confirmedRejection_movesToRejected() {
        Order o = newOrder();
        service.markRiskAccepted(o);
        service.markSubmitting(o);

        OrderResult rejected = OrderResult.failure("insufficient balance", "{}");
        service.recordBrokerResult(o, rejected);

        assertThat(o.getStatus()).isEqualTo(OrderStatus.REJECTED);
        assertThat(o.getFailureReason()).isEqualTo("insufficient balance");
    }

    @Test
    @DisplayName("markRiskRejected: a risk-rejected order records the reason and never proceeds to submission")
    void markRiskRejected_recordsReason() {
        Order o = newOrder();
        service.markRiskRejected(o, "daily loss limit reached");

        assertThat(o.getStatus()).isEqualTo(OrderStatus.RISK_REJECTED);
        assertThat(o.getFailureReason()).isEqualTo("daily loss limit reached");
    }

    // ── Cancellation ──────────────────────────────────────────────

    @Test
    @DisplayName("markCancelRequested then markCancelled: both timestamps set correctly")
    void cancelFlow_setsTimestamps() {
        Order o = newOrder();
        service.markRiskAccepted(o);
        service.markSubmitting(o);
        OrderResult ack = new OrderResult(true, "b1", o.getClientOrderId(), "NEW", null, null, "{}", null, List.of());
        service.recordBrokerResult(o, ack);

        service.markCancelRequested(o);
        assertThat(o.getStatus()).isEqualTo(OrderStatus.CANCEL_PENDING);
        assertThat(o.getCancelRequestedAt()).isNotNull();

        service.markCancelled(o);
        assertThat(o.getStatus()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(o.getCancelledAt()).isNotNull();
    }

    @Test
    @DisplayName("markCancelled: an order the exchange cancels on its own can be marked CANCELLED")
    void exchangeInitiatedCancel_isLegal() {
        Order o = newOrder();
        service.markRiskAccepted(o);
        service.markSubmitting(o);
        service.recordBrokerResult(o, new OrderResult(true, "b1", o.getClientOrderId(), "NEW", null, null, "{}", null, List.of()));

        service.markCancelled(o);

        assertThat(o.getStatus()).isEqualTo(OrderStatus.CANCELLED);
    }

    // ── Illegal transitions — the state machine's own invariant enforcement ────

    @Test
    @DisplayName("illegal transition: submitting a CREATED order (skipping RISK_ACCEPTED) throws rather than silently proceeding")
    void illegalTransition_skippingRiskAccepted_throws() {
        Order o = newOrder();
        assertThatThrownBy(() -> service.markSubmitting(o)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("illegal transition: a FILLED order (terminal) cannot transition anywhere else")
    void illegalTransition_fromTerminalState_throws() {
        Order o = newOrder();
        service.markRiskAccepted(o);
        service.markSubmitting(o);
        OrderResult filled = new OrderResult(true, "b1", o.getClientOrderId(), "FILLED",
            BigDecimal.valueOf(1.0), BigDecimal.valueOf(100), "{}", null, List.of());
        service.recordBrokerResult(o, filled);

        assertThatThrownBy(() -> service.markCancelRequested(o)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("illegal transition: recording a broker result on a CREATED order (never submitted) throws")
    void illegalTransition_recordResultBeforeSubmitting_throws() {
        Order o = newOrder();
        OrderResult result = new OrderResult(true, "b1", o.getClientOrderId(), "FILLED",
            BigDecimal.valueOf(1.0), BigDecimal.valueOf(100), "{}", null, List.of());
        assertThatThrownBy(() -> service.recordBrokerResult(o, result)).isInstanceOf(IllegalStateException.class);
    }

    // ── generateClientOrderId ──────────────────────────────────────────────────

    @Test
    @DisplayName("generateClientOrderId: stays within Binance's own documented 36-character limit even for a full-length UUID basis, unlike the old \"sig-\" + UUID format it replaces (4 + 36 = 40, over the limit)")
    void generateClientOrderId_staysWithinBinanceLengthLimit() {
        String uuidBasis = java.util.UUID.randomUUID().toString();
        assertThat(uuidBasis.length()).isEqualTo(36); // confirms the premise: a real signal id is genuinely this long

        String result = OrderService.generateClientOrderId("tv-s", uuidBasis);

        assertThat(result.length()).isLessThanOrEqualTo(36);
    }

    @Test
    @DisplayName("generateClientOrderId: is deterministic -- the same basis always produces the same id, which is what makes it usable as a genuine idempotency key rather than a fresh random string on every call")
    void generateClientOrderId_isDeterministic() {
        String basis = "signal-abc-123";

        String first = OrderService.generateClientOrderId("tv-s", basis);
        String second = OrderService.generateClientOrderId("tv-s", basis);

        assertThat(first).isEqualTo(second);
    }

    @Test
    @DisplayName("generateClientOrderId: different bases produce different ids -- no fixed/degenerate output regardless of input")
    void generateClientOrderId_differentBasesProduceDifferentIds() {
        String id1 = OrderService.generateClientOrderId("tv-s", "signal-1");
        String id2 = OrderService.generateClientOrderId("tv-s", "signal-2");

        assertThat(id1).isNotEqualTo(id2);
    }

    @Test
    @DisplayName("generateClientOrderId: includes the given prefix, so a client order id is still human-identifiable by its origin (e.g. a signal-driven order vs. a manual one) even though the rest is an opaque hash")
    void generateClientOrderId_includesPrefix() {
        String result = OrderService.generateClientOrderId("tv-s", "some-signal-id");

        assertThat(result).startsWith("tv-s-");
    }

    @Test
    @DisplayName("generateClientOrderId: every OCO-family prefix this codebase actually uses (entry, resize, late-fill, remainder) stays within Binance's 36-character limit for a real position id plus a realistic timestamp-length suffix")
    void generateClientOrderId_everyOcoPrefix_staysWithinLengthLimit() {
        String positionId = java.util.UUID.randomUUID().toString();
        long timestamp = System.currentTimeMillis();

        assertThat(OrderService.generateClientOrderId("tv-o", positionId + ":OCO").length()).isLessThanOrEqualTo(36);
        assertThat(OrderService.generateClientOrderId("tv-r", positionId + ":RESIZE:" + timestamp).length()).isLessThanOrEqualTo(36);
        assertThat(OrderService.generateClientOrderId("tv-l", positionId + ":LATEFILL:" + timestamp).length()).isLessThanOrEqualTo(36);
        assertThat(OrderService.generateClientOrderId("tv-rem", positionId + ":REMAINDER:" + timestamp).length()).isLessThanOrEqualTo(36);
    }

    // ── recordOcoCancelResult ──────────────────────────────────────────────────

    @Test
    @DisplayName("recordOcoCancelResult: a successful cancel transitions the matching OMS Order all the way to CANCELLED (via CANCEL_PENDING)")
    void recordOcoCancelResult_success_transitionsToCancelled() {
        Order ocoOrder = new Order();
        ocoOrder.setId("oco-oms-1");
        ocoOrder.setBrokerOrderId("oco-999");
        ocoOrder.setStatus(OrderStatus.ACKNOWLEDGED);
        when(orderRepo.findByCredentialIdAndSymbolAndBrokerOrderId("cred-1", "BTCUSDT", "oco-999")).thenReturn(java.util.Optional.of(ocoOrder));

        service.recordOcoCancelResult("cred-1", "BTCUSDT", "oco-999", new OcoOrderResult(true, "oco-999", "{}", null));

        assertThat(ocoOrder.getStatus()).isEqualTo(OrderStatus.CANCELLED);
    }

    @Test
    @DisplayName("recordOcoCancelResult: a failed cancel attempt transitions to UNKNOWN, not CANCELLED and not left at CANCEL_PENDING -- a failed cancel request genuinely doesn't tell us whether the OCO is still live")
    void recordOcoCancelResult_failure_transitionsToUnknown() {
        Order ocoOrder = new Order();
        ocoOrder.setId("oco-oms-1");
        ocoOrder.setBrokerOrderId("oco-999");
        ocoOrder.setStatus(OrderStatus.ACKNOWLEDGED);
        when(orderRepo.findByCredentialIdAndSymbolAndBrokerOrderId("cred-1", "BTCUSDT", "oco-999")).thenReturn(java.util.Optional.of(ocoOrder));

        service.recordOcoCancelResult("cred-1", "BTCUSDT", "oco-999", new OcoOrderResult(false, "oco-999", "{}", "network timeout"));

        assertThat(ocoOrder.getStatus()).isEqualTo(OrderStatus.UNKNOWN);
    }

    @Test
    @DisplayName("recordOcoCancelResult: no matching OMS Order (an OCO placed before this session's OMS wiring existed, or simply not found) is a silent no-op, not an error")
    void recordOcoCancelResult_noMatchingOrder_silentNoOp() {
        when(orderRepo.findByCredentialIdAndSymbolAndBrokerOrderId("cred-1", "BTCUSDT", "oco-999")).thenReturn(java.util.Optional.empty());

        service.recordOcoCancelResult("cred-1", "BTCUSDT", "oco-999", new OcoOrderResult(true, "oco-999", "{}", null));

        verify(orderRepo, never()).save(any());
    }

    @Test
    @DisplayName("recordOcoCancelResult: a null ocoOrderListId is handled gracefully -- never looks anything up, never throws")
    void recordOcoCancelResult_nullOcoOrderListId_handledGracefully() {
        service.recordOcoCancelResult("cred-1", "BTCUSDT", null, new OcoOrderResult(true, null, "{}", null));

        verify(orderRepo, never()).findByCredentialIdAndSymbolAndBrokerOrderId(any(), any(), any());
    }

    // ── recordOcoFillResult ───────────────────────────────────────────

    @Test
    @DisplayName("recordOcoFillResult: a full fill transitions the matching OMS Order to FILLED")
    void recordOcoFillResult_fullFill_transitionsToFilled() {
        Order ocoOrder = new Order();
        ocoOrder.setId("oco-oms-1");
        ocoOrder.setBrokerOrderId("oco-999");
        ocoOrder.setStatus(OrderStatus.ACKNOWLEDGED);
        when(orderRepo.findByCredentialIdAndSymbolAndBrokerOrderId("cred-1", "BTCUSDT", "oco-999")).thenReturn(java.util.Optional.of(ocoOrder));

        service.recordOcoFillResult("cred-1", "BTCUSDT", "oco-999", true);

        assertThat(ocoOrder.getStatus()).isEqualTo(OrderStatus.FILLED);
    }

    @Test
    @DisplayName("recordOcoFillResult: a partial fill transitions the matching OMS Order to PARTIALLY_FILLED, not FILLED")
    void recordOcoFillResult_partialFill_transitionsToPartiallyFilled() {
        Order ocoOrder = new Order();
        ocoOrder.setId("oco-oms-1");
        ocoOrder.setBrokerOrderId("oco-999");
        ocoOrder.setStatus(OrderStatus.ACKNOWLEDGED);
        when(orderRepo.findByCredentialIdAndSymbolAndBrokerOrderId("cred-1", "BTCUSDT", "oco-999")).thenReturn(java.util.Optional.of(ocoOrder));

        service.recordOcoFillResult("cred-1", "BTCUSDT", "oco-999", false);

        assertThat(ocoOrder.getStatus()).isEqualTo(OrderStatus.PARTIALLY_FILLED);
    }

    @Test
    @DisplayName("recordOcoFillResult: no matching OMS Order (an OCO placed before this session's OMS wiring existed) is a silent no-op, not an error")
    void recordOcoFillResult_noMatchingOrder_silentNoOp() {
        when(orderRepo.findByCredentialIdAndSymbolAndBrokerOrderId("cred-1", "BTCUSDT", "oco-999")).thenReturn(java.util.Optional.empty());

        service.recordOcoFillResult("cred-1", "BTCUSDT", "oco-999", true);

        verify(mongoTemplate, never()).updateFirst(any(), any(org.springframework.data.mongodb.core.query.Update.class), eq(Order.class));
    }

    @Test
    @DisplayName("recordOcoFillResult: a null ocoOrderListId is handled gracefully -- never looks anything up, never throws")
    void recordOcoFillResult_nullOcoOrderListId_handledGracefully() {
        service.recordOcoFillResult("cred-1", "BTCUSDT", null, true);

        verify(orderRepo, never()).findByCredentialIdAndSymbolAndBrokerOrderId(any(), any(), any());
    }

    // ── transition atomicity ───────────────────────────────────────────────

    @Test
    @DisplayName("markRiskAccepted: a successful conditional update (modifiedCount=1, the default stub) transitions normally, no exception")
    void markRiskAccepted_wonRace_transitionsNormally() {
        Order o = newOrder();

        Order result = service.markRiskAccepted(o);

        assertThat(result.getStatus()).isEqualTo(OrderStatus.RISK_ACCEPTED);
    }

    @Test
    @DisplayName("markRiskAccepted: a lost race (another process already changed the status first -- modifiedCount=0) throws a clear, distinct exception rather than silently succeeding with a stale write")
    void markRiskAccepted_lostRace_throwsClearException() {
        Order o = newOrder();
        when(mongoTemplate.updateFirst(any(), any(org.springframework.data.mongodb.core.query.Update.class), eq(Order.class)))
            .thenReturn(com.mongodb.client.result.UpdateResult.acknowledged(0, 0L, null));

        assertThatThrownBy(() -> service.markRiskAccepted(o))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Lost a race");
    }

    // ── trade event ledger ────────────────────────────────────────

    @Test
    @DisplayName("create: records an ORDER_CREATED trade event -- the actual start of an order's own event timeline")
    void create_recordsOrderCreatedEvent() {
        newOrder();

        ArgumentCaptor<com.tradevision.model.TradeEvent> captor = ArgumentCaptor.forClass(com.tradevision.model.TradeEvent.class);
        verify(tradeEventRepo).save(captor.capture());
        assertThat(captor.getValue().getEventType()).isEqualTo("ORDER_CREATED");
    }

    @Test
    @DisplayName("markRiskAccepted: records an ORDER_RISK_ACCEPTED trade event on a successful transition")
    void markRiskAccepted_recordsTransitionEvent() {
        Order o = newOrder();
        reset(tradeEventRepo); // ignore the ORDER_CREATED event from newOrder() itself, isolate this specific transition

        service.markRiskAccepted(o);

        ArgumentCaptor<com.tradevision.model.TradeEvent> captor = ArgumentCaptor.forClass(com.tradevision.model.TradeEvent.class);
        verify(tradeEventRepo).save(captor.capture());
        assertThat(captor.getValue().getEventType()).isEqualTo("ORDER_RISK_ACCEPTED");
    }

    @Test
    @DisplayName("markRiskAccepted: a trade-event recording failure never blocks or undoes the transition that already succeeded -- non-fatal, additive, same guarantee as every other observability write this session")
    void tradeEventRecordingFailure_neverBlocksTransition() {
        Order o = newOrder();
        when(tradeEventRepo.save(any())).thenThrow(new RuntimeException("simulated infrastructure failure"));

        Order result = service.markRiskAccepted(o);

        assertThat(result.getStatus()).isEqualTo(OrderStatus.RISK_ACCEPTED);
    }

    // ── recoverStuckSubmittingOrders ────────────────────────────────────────

    @Test
    @DisplayName("recoverStuckSubmittingOrders: an order stuck in SUBMITTING is marked UNKNOWN and a CRITICAL incident is raised, covering the process-crash case that HTTP-error-based recovery alone could never see")
    void recoverStuckSubmittingOrders_marksUnknownAndRaisesIncident() {
        Order stuck = new Order();
        stuck.setId("order1");
        stuck.setUserId("user1");
        stuck.setCredentialId("cred1");
        stuck.setSymbol("BTCUSDT");
        stuck.setClientOrderId("tv-s-abc123");
        stuck.setStatus(OrderStatus.SUBMITTING);
        stuck.setCreatedAt(java.time.LocalDateTime.now().minusMinutes(10));
        when(orderRepo.findByStatusAndCreatedAtBefore(eq(OrderStatus.SUBMITTING), any())).thenReturn(List.of(stuck));
        when(orderRepo.save(any())).thenAnswer(i -> i.getArguments()[0]);

        service.recoverStuckSubmittingOrders();

        assertThat(stuck.getStatus()).isEqualTo(OrderStatus.UNKNOWN);
        verify(incidentService).raiseCritical(eq("user1"), eq("cred1"), any(), eq("order1"), eq("BTCUSDT"), eq("ORDER_STUCK_IN_SUBMITTING"), any());
    }

    @Test
    @DisplayName("recoverStuckSubmittingOrders: no stuck orders found -- does nothing, no incident raised")
    void recoverStuckSubmittingOrders_noneStuck_doesNothing() {
        when(orderRepo.findByStatusAndCreatedAtBefore(eq(OrderStatus.SUBMITTING), any())).thenReturn(List.of());

        service.recoverStuckSubmittingOrders();

        verify(incidentService, never()).raiseCritical(any(), any(), any(), any(), any(), any(), any());
    }

    /**
     * Graceful shutdown must stop this scheduled method from starting new work.
     */
    @Test
    @DisplayName("recoverStuckSubmittingOrders: does nothing at all when the process is shutting down")
    void recoverStuckSubmittingOrders_shuttingDown_doesNothing() {
        when(shutdownState.isShuttingDown()).thenReturn(true);

        service.recoverStuckSubmittingOrders();

        verify(orderRepo, never()).findByStatusAndCreatedAtBefore(any(), any());
    }

    @Test
    @DisplayName("recoverStuckSubmittingOrders: a failure handling ONE stuck order does not stop the sweep from processing the rest")
    void recoverStuckSubmittingOrders_oneFailure_doesNotStopTheRest() {
        Order first = new Order();
        first.setId("order1"); first.setStatus(OrderStatus.SUBMITTING); first.setCreatedAt(java.time.LocalDateTime.now().minusMinutes(10));
        Order second = new Order();
        second.setId("order2"); second.setStatus(OrderStatus.SUBMITTING); second.setCreatedAt(java.time.LocalDateTime.now().minusMinutes(10));
        when(orderRepo.findByStatusAndCreatedAtBefore(eq(OrderStatus.SUBMITTING), any())).thenReturn(List.of(first, second));
        when(orderRepo.save(any())).thenAnswer(i -> {
            Order arg = i.getArgument(0);
            if ("order1".equals(arg.getId())) throw new RuntimeException("simulated database failure for the first order only");
            return arg;
        });

        // Must not throw -- the second order's own recovery must still be attempted.
        service.recoverStuckSubmittingOrders();

        assertThat(second.getStatus()).isEqualTo(OrderStatus.UNKNOWN);
    }

    /**
     * Whether or not exchangeCallStartedAt was set changes the incident message's wording,
     * even though both cases still mark UNKNOWN and escalate, giving a human reviewing
     * the incident a materially more informative starting point.
     */
    @Test
    @DisplayName("recoverStuckSubmittingOrders: exchangeCallStartedAt is null -- the incident message states this order likely never reached the exchange at all")
    void recoverStuckSubmittingOrders_neverReachedExchange_messageReflectsThat() {
        Order stuck = new Order();
        stuck.setId("order1"); stuck.setStatus(OrderStatus.SUBMITTING);
        stuck.setCreatedAt(java.time.LocalDateTime.now().minusMinutes(10));
        stuck.setExchangeCallStartedAt(null);
        when(orderRepo.findByStatusAndCreatedAtBefore(eq(OrderStatus.SUBMITTING), any())).thenReturn(List.of(stuck));
        when(orderRepo.save(any())).thenAnswer(i -> i.getArguments()[0]);

        service.recoverStuckSubmittingOrders();

        assertThat(stuck.getStatus()).isEqualTo(OrderStatus.UNKNOWN);
        verify(incidentService).raiseCritical(any(), any(), any(), any(), any(), any(),
            argThat(reason -> reason.toString().contains("never reached the point of a real network call")));
    }

    @Test
    @DisplayName("recoverStuckSubmittingOrders: exchangeCallStartedAt IS set -- the incident message states the real exchange call was actually sent")
    void recoverStuckSubmittingOrders_mayHaveReachedExchange_messageReflectsThat() {
        Order stuck = new Order();
        stuck.setId("order1"); stuck.setStatus(OrderStatus.SUBMITTING);
        stuck.setCreatedAt(java.time.LocalDateTime.now().minusMinutes(10));
        stuck.setExchangeCallStartedAt(java.time.LocalDateTime.now().minusMinutes(9));
        when(orderRepo.findByStatusAndCreatedAtBefore(eq(OrderStatus.SUBMITTING), any())).thenReturn(List.of(stuck));
        when(orderRepo.save(any())).thenAnswer(i -> i.getArguments()[0]);

        service.recoverStuckSubmittingOrders();

        assertThat(stuck.getStatus()).isEqualTo(OrderStatus.UNKNOWN);
        verify(incidentService).raiseCritical(any(), any(), any(), any(), any(), any(),
            argThat(reason -> reason.toString().contains("was actually sent")));
    }

    // ── Broker verification after marking UNKNOWN ──

    private com.tradevision.model.BrokerCredential activeCredential() {
        var credential = new com.tradevision.model.BrokerCredential();
        credential.setId("cred1");
        credential.setActive(true);
        credential.setMode(com.tradevision.model.BrokerMode.TESTNET);
        return credential;
    }

    private Order stuckOrder() {
        Order stuck = new Order();
        stuck.setId("order1"); stuck.setUserId("user1"); stuck.setCredentialId("cred1");
        stuck.setSymbol("BTCUSDT"); stuck.setClientOrderId("tv-s-abc123");
        stuck.setStatus(OrderStatus.SUBMITTING); stuck.setRequestedQuantity(BigDecimal.valueOf(1.0));
        stuck.setCreatedAt(java.time.LocalDateTime.now().minusMinutes(10));
        return stuck;
    }

    @Test
    @DisplayName("recoverStuckSubmittingOrders: broker confirms the order actually FILLED -- transitions the order to FILLED with the real broker order id, instead of leaving it at UNKNOWN forever")
    void recoverStuckSubmittingOrders_brokerConfirmsFilled_transitionsToFilled() {
        Order stuck = stuckOrder();
        when(orderRepo.findByStatusAndCreatedAtBefore(eq(OrderStatus.SUBMITTING), any())).thenReturn(List.of(stuck));
        when(credentialRepo.findById("cred1")).thenReturn(java.util.Optional.of(activeCredential()));
        when(credentialService.adapterForCredential(any())).thenReturn(adapter);
        when(credentialService.decrypt(any(), eq(true))).thenReturn("key");
        when(credentialService.decrypt(any(), eq(false))).thenReturn("secret");
        when(adapter.getOrderStatusByClientOrderId(any(), any(), any(), any(), eq("tv-s-abc123")))
            .thenReturn(new com.tradevision.service.broker.dto.OrderStatusInfo("FILLED", BigDecimal.valueOf(1.0),
                BigDecimal.valueOf(100.0), "{\"orderId\":\"real-broker-order-99\",\"status\":\"FILLED\",\"executedQty\":\"1.0\"}"));

        service.recoverStuckSubmittingOrders();

        assertThat(stuck.getStatus()).isEqualTo(OrderStatus.FILLED);
        assertThat(stuck.getBrokerOrderId()).isEqualTo("real-broker-order-99");
        // Not left at UNKNOWN, so PositionMonitorService.reconcileEntryOrders' own
        // "FILLED BUY order with no Position yet" sweep can find and protect it.
    }

    @Test
    @DisplayName("recoverStuckSubmittingOrders: broker confirms the order genuinely never existed (-2013) -- transitions to REJECTED, safe to treat as never having happened")
    void recoverStuckSubmittingOrders_brokerConfirmsNeverExisted_transitionsToRejected() {
        Order stuck = stuckOrder();
        when(orderRepo.findByStatusAndCreatedAtBefore(eq(OrderStatus.SUBMITTING), any())).thenReturn(List.of(stuck));
        when(credentialRepo.findById("cred1")).thenReturn(java.util.Optional.of(activeCredential()));
        when(credentialService.adapterForCredential(any())).thenReturn(adapter);
        when(credentialService.decrypt(any(), eq(true))).thenReturn("key");
        when(credentialService.decrypt(any(), eq(false))).thenReturn("secret");
        when(adapter.getOrderStatusByClientOrderId(any(), any(), any(), any(), eq("tv-s-abc123")))
            .thenThrow(new RuntimeException("Binance error -2013: Order does not exist."));

        service.recoverStuckSubmittingOrders();

        assertThat(stuck.getStatus()).isEqualTo(OrderStatus.REJECTED);
    }

    // ── Partial fills on CANCELED/EXPIRED must not be dropped as REJECTED ──

    @Test
    @DisplayName("recoverStuckSubmittingOrders: broker confirms the order was CANCELED but PARTIALLY filled first -- the real fill is preserved (PARTIALLY_FILLED), not discarded as REJECTED")
    void recoverStuckSubmittingOrders_brokerConfirmsCanceledWithPartialFill_preservesFill() {
        Order stuck = stuckOrder(); // requestedQuantity = 1.0
        when(orderRepo.findByStatusAndCreatedAtBefore(eq(OrderStatus.SUBMITTING), any())).thenReturn(List.of(stuck));
        when(credentialRepo.findById("cred1")).thenReturn(java.util.Optional.of(activeCredential()));
        when(credentialService.adapterForCredential(any())).thenReturn(adapter);
        when(credentialService.decrypt(any(), eq(true))).thenReturn("key");
        when(credentialService.decrypt(any(), eq(false))).thenReturn("secret");
        when(adapter.getOrderStatusByClientOrderId(any(), any(), any(), any(), eq("tv-s-abc123")))
            .thenReturn(new com.tradevision.service.broker.dto.OrderStatusInfo("CANCELED", BigDecimal.valueOf(0.4),
                BigDecimal.valueOf(100.0), "{\"orderId\":\"real-broker-order-99\",\"status\":\"CANCELED\",\"executedQty\":\"0.4\"}"));

        service.recoverStuckSubmittingOrders();

        // A CANCELED status with a nonzero executed quantity means real coins were
        // already bought on the exchange, so the fill must be preserved, not discarded.
        assertThat(stuck.getStatus()).isEqualTo(OrderStatus.PARTIALLY_FILLED);
        assertThat(stuck.getFilledQuantity()).isEqualByComparingTo(BigDecimal.valueOf(0.4));
        assertThat(stuck.getBrokerOrderId()).isEqualTo("real-broker-order-99");
    }

    @Test
    @DisplayName("recoverStuckSubmittingOrders: broker confirms the order EXPIRED but was FULLY filled first -- the real fill is preserved via recordBrokerResult's dedicated EXPIRED branch, not discarded as REJECTED")
    void recoverStuckSubmittingOrders_brokerConfirmsExpiredWithFullFill_preservesFill() {
        Order stuck = stuckOrder(); // requestedQuantity = 1.0
        when(orderRepo.findByStatusAndCreatedAtBefore(eq(OrderStatus.SUBMITTING), any())).thenReturn(List.of(stuck));
        when(credentialRepo.findById("cred1")).thenReturn(java.util.Optional.of(activeCredential()));
        when(credentialService.adapterForCredential(any())).thenReturn(adapter);
        when(credentialService.decrypt(any(), eq(true))).thenReturn("key");
        when(credentialService.decrypt(any(), eq(false))).thenReturn("secret");
        when(adapter.getOrderStatusByClientOrderId(any(), any(), any(), any(), eq("tv-s-abc123")))
            .thenReturn(new com.tradevision.service.broker.dto.OrderStatusInfo("EXPIRED", BigDecimal.valueOf(1.0),
                BigDecimal.valueOf(100.0), "{\"orderId\":\"real-broker-order-99\",\"status\":\"EXPIRED\",\"executedQty\":\"1.0\"}"));

        service.recoverStuckSubmittingOrders();

        // recordBrokerResult's EXPIRED branch is checked ahead of the generic quantity-based
        // classification, since the exchange's own reported terminal status always wins,
        // so this correctly lands on EXPIRED with the real quantity recorded, not on
        // REJECTED with the fill discarded and not on FILLED either (status already
        // says EXPIRED, not FILLED).
        assertThat(stuck.getStatus()).isEqualTo(OrderStatus.EXPIRED);
        assertThat(stuck.getFilledQuantity()).isEqualByComparingTo(BigDecimal.valueOf(1.0));
    }

    @Test
    @DisplayName("recoverStuckSubmittingOrders: broker confirms the order EXPIRED with a genuine PARTIAL fill -- lands on the dedicated EXPIRED branch with the real quantity recorded, not discarded")
    void recoverStuckSubmittingOrders_brokerConfirmsExpiredWithPartialFill_preservesFill() {
        Order stuck = stuckOrder(); // requestedQuantity = 1.0
        when(orderRepo.findByStatusAndCreatedAtBefore(eq(OrderStatus.SUBMITTING), any())).thenReturn(List.of(stuck));
        when(credentialRepo.findById("cred1")).thenReturn(java.util.Optional.of(activeCredential()));
        when(credentialService.adapterForCredential(any())).thenReturn(adapter);
        when(credentialService.decrypt(any(), eq(true))).thenReturn("key");
        when(credentialService.decrypt(any(), eq(false))).thenReturn("secret");
        when(adapter.getOrderStatusByClientOrderId(any(), any(), any(), any(), eq("tv-s-abc123")))
            .thenReturn(new com.tradevision.service.broker.dto.OrderStatusInfo("EXPIRED_IN_MATCH", BigDecimal.valueOf(0.25),
                BigDecimal.valueOf(100.0), "{\"orderId\":\"real-broker-order-99\",\"status\":\"EXPIRED_IN_MATCH\",\"executedQty\":\"0.25\"}"));

        service.recoverStuckSubmittingOrders();

        assertThat(stuck.getFilledQuantity()).isEqualByComparingTo(BigDecimal.valueOf(0.25));
        assertThat(stuck.getStatus()).isNotEqualTo(OrderStatus.REJECTED);
    }

    @Test
    @DisplayName("recoverStuckSubmittingOrders: broker confirms CANCELED with genuinely ZERO fill -- still safely treated as REJECTED, since there is nothing real to lose")
    void recoverStuckSubmittingOrders_brokerConfirmsCanceledWithZeroFill_stillRejected() {
        Order stuck = stuckOrder();
        when(orderRepo.findByStatusAndCreatedAtBefore(eq(OrderStatus.SUBMITTING), any())).thenReturn(List.of(stuck));
        when(credentialRepo.findById("cred1")).thenReturn(java.util.Optional.of(activeCredential()));
        when(credentialService.adapterForCredential(any())).thenReturn(adapter);
        when(credentialService.decrypt(any(), eq(true))).thenReturn("key");
        when(credentialService.decrypt(any(), eq(false))).thenReturn("secret");
        when(adapter.getOrderStatusByClientOrderId(any(), any(), any(), any(), eq("tv-s-abc123")))
            .thenReturn(new com.tradevision.service.broker.dto.OrderStatusInfo("CANCELED", BigDecimal.ZERO,
                null, "{\"orderId\":\"real-broker-order-99\",\"status\":\"CANCELED\",\"executedQty\":\"0\"}"));

        service.recoverStuckSubmittingOrders();

        assertThat(stuck.getStatus()).isEqualTo(OrderStatus.REJECTED);
    }

    @Test
    @DisplayName("recoverStuckSubmittingOrders: broker verification itself fails (network error, not a confirmed absence) -- transitions to RECONCILIATION_REQUIRED, not silently treated as rejected")
    void recoverStuckSubmittingOrders_verificationFails_transitionsToReconciliationRequired() {
        Order stuck = stuckOrder();
        when(orderRepo.findByStatusAndCreatedAtBefore(eq(OrderStatus.SUBMITTING), any())).thenReturn(List.of(stuck));
        when(credentialRepo.findById("cred1")).thenReturn(java.util.Optional.of(activeCredential()));
        when(credentialService.adapterForCredential(any())).thenReturn(adapter);
        when(credentialService.decrypt(any(), eq(true))).thenReturn("key");
        when(credentialService.decrypt(any(), eq(false))).thenReturn("secret");
        when(adapter.getOrderStatusByClientOrderId(any(), any(), any(), any(), eq("tv-s-abc123")))
            .thenThrow(new RuntimeException("connection timeout"));

        service.recoverStuckSubmittingOrders();

        assertThat(stuck.getStatus()).isEqualTo(OrderStatus.RECONCILIATION_REQUIRED);
    }

    @Test
    @DisplayName("recoverStuckSubmittingOrders: credential is missing or inactive -- leaves the order at UNKNOWN rather than throwing")
    void recoverStuckSubmittingOrders_credentialMissing_leavesAtUnknown() {
        Order stuck = stuckOrder();
        when(orderRepo.findByStatusAndCreatedAtBefore(eq(OrderStatus.SUBMITTING), any())).thenReturn(List.of(stuck));
        when(credentialRepo.findById("cred1")).thenReturn(java.util.Optional.empty());

        service.recoverStuckSubmittingOrders();

        assertThat(stuck.getStatus()).isEqualTo(OrderStatus.UNKNOWN);
        verifyNoInteractions(adapter);
    }

    /**
     * markExchangeCallStarted stamps the field as a plain, non-fatal field write (same
     * pattern as recordProtectionPlaced), never blocking or altering the caller's own flow.
     * It writes via a targeted mongoTemplate field-level $set rather than a whole-document
     * orderRepo.save(), so this is asserted by verifying the mongoTemplate call.
     */
    @Test
    @DisplayName("markExchangeCallStarted: stamps exchangeCallStartedAt via a targeted field update, matching the same pure-field-stamp pattern as recordProtectionPlaced")
    void markExchangeCallStarted_stampsFieldAndSaves() {
        Order order = new Order();
        order.setId("order1");

        service.markExchangeCallStarted(order);

        assertThat(order.getExchangeCallStartedAt()).isNotNull();
        ArgumentCaptor<org.springframework.data.mongodb.core.query.Update> updateCaptor =
            ArgumentCaptor.forClass(org.springframework.data.mongodb.core.query.Update.class);
        verify(mongoTemplate).updateFirst(any(), updateCaptor.capture(), eq(Order.class));
        assertThat(updateCaptor.getValue().getUpdateObject().get("$set", org.bson.Document.class).get("exchangeCallStartedAt"))
            .isEqualTo(order.getExchangeCallStartedAt());
        verify(orderRepo, never()).save(any());
    }

    @Test
    @DisplayName("markExchangeCallStarted: a write failure is non-fatal -- never throws, since this is a recovery aid, not a precondition for the real exchange call")
    void markExchangeCallStarted_saveFails_doesNotThrow() {
        Order order = new Order();
        order.setId("order1");
        when(mongoTemplate.updateFirst(any(), any(org.springframework.data.mongodb.core.query.Update.class), eq(Order.class)))
            .thenThrow(new RuntimeException("simulated database failure"));

        service.markExchangeCallStarted(order); // must not throw
    }

    // ── recordOcoPlacementResult ──────────────────────────────────────────────

    @Test
    @DisplayName("recordOcoPlacementResult: a successful OCO placement moves SUBMITTING -> ACKNOWLEDGED with the real broker order id recorded")
    void recordOcoPlacementResult_success_movesToAcknowledged() {
        Order o = newOrder();
        service.markRiskAccepted(o);
        service.markSubmitting(o);

        Order result = service.recordOcoPlacementResult(o, new OcoOrderResult(true, "oco-1", "{}", null));

        assertThat(result.getStatus()).isEqualTo(OrderStatus.ACKNOWLEDGED);
        assertThat(result.getBrokerOrderId()).isEqualTo("oco-1");
        assertThat(result.getBrokerAckAt()).isNotNull();
    }

    @Test
    @DisplayName("recordOcoPlacementResult: a failed OCO placement moves SUBMITTING -> REJECTED with the failure reason recorded")
    void recordOcoPlacementResult_failure_movesToRejected() {
        Order o = newOrder();
        service.markRiskAccepted(o);
        service.markSubmitting(o);

        Order result = service.recordOcoPlacementResult(o, new OcoOrderResult(false, null, "{}", "insufficient balance"));

        assertThat(result.getStatus()).isEqualTo(OrderStatus.REJECTED);
        assertThat(result.getFailureReason()).isEqualTo("insufficient balance");
    }

    @Test
    @DisplayName("recordOcoPlacementResult: a lost race (another process already changed the status first) throws a clear exception, proving this method's own atomic update genuinely guards against a concurrent stale write")
    void recordOcoPlacementResult_lostRace_throwsClearException() {
        Order o = newOrder();
        service.markRiskAccepted(o);
        service.markSubmitting(o);
        when(mongoTemplate.updateFirst(any(), any(org.springframework.data.mongodb.core.query.Update.class), eq(Order.class)))
            .thenReturn(com.mongodb.client.result.UpdateResult.acknowledged(0, 0L, null));

        assertThatThrownBy(() -> service.recordOcoPlacementResult(o, new OcoOrderResult(true, "oco-1", "{}", null)))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Lost a race");
    }

    // ── recordPlacementResult: the account stream recorded the fill first ──

    private Order submittingOrder() {
        Order o = newOrder();
        o.setId("order-1");
        service.markRiskAccepted(o);
        service.markSubmitting(o);
        return o;
    }

    private Order storedCopy(OrderStatus status, String filled) {
        Order stored = new Order();
        stored.setId("order-1");
        stored.setClientOrderId("test-client-order-id-1");
        stored.setRequestedQuantity(BigDecimal.valueOf(1.0));
        stored.setFilledQuantity(new BigDecimal(filled));
        stored.setStatus(status);
        return stored;
    }

    @Test
    @DisplayName("recordPlacementResult: the account stream already recorded the same fill -- returns the stored FILLED order instead of failing the request")
    void recordPlacementResult_streamRecordedFillFirst_returnsStoredOrder() {
        Order o = submittingOrder();
        when(mongoTemplate.updateFirst(any(), any(org.springframework.data.mongodb.core.query.Update.class), eq(Order.class)))
            .thenReturn(com.mongodb.client.result.UpdateResult.acknowledged(0, 0L, null));
        Order stored = storedCopy(OrderStatus.FILLED, "1.0");
        when(orderRepo.findById("order-1")).thenReturn(java.util.Optional.of(stored));

        OrderResult filled = new OrderResult(true, "b1", o.getClientOrderId(), "FILLED",
            BigDecimal.valueOf(1.0), BigDecimal.valueOf(100.5), "{}", null, List.of());
        Order result = service.recordPlacementResult(o, filled);

        assertThat(result).isSameAs(stored);
        assertThat(result.getStatus()).isEqualTo(OrderStatus.FILLED);
    }

    @Test
    @DisplayName("recordPlacementResult: the stream recorded a partial fill and the response reports the full fill -- the fuller result is applied on top")
    void recordPlacementResult_streamRecordedPartial_appliesFullerResponse() {
        Order o = submittingOrder();
        when(mongoTemplate.updateFirst(any(), any(org.springframework.data.mongodb.core.query.Update.class), eq(Order.class)))
            .thenReturn(com.mongodb.client.result.UpdateResult.acknowledged(0, 0L, null))
            .thenReturn(com.mongodb.client.result.UpdateResult.acknowledged(1, 1L, null));
        when(orderRepo.findById("order-1")).thenReturn(java.util.Optional.of(storedCopy(OrderStatus.PARTIALLY_FILLED, "0.4")));

        OrderResult filled = new OrderResult(true, "b1", o.getClientOrderId(), "FILLED",
            BigDecimal.valueOf(1.0), BigDecimal.valueOf(100.5), "{}", null, List.of());
        Order result = service.recordPlacementResult(o, filled);

        assertThat(result.getStatus()).isEqualTo(OrderStatus.FILLED);
        assertThat(result.getFilledQuantity()).isEqualByComparingTo("1.0");
    }

    @Test
    @DisplayName("recordPlacementResult: with no race it behaves exactly like recordBrokerResult")
    void recordPlacementResult_noRace_recordsResult() {
        Order o = submittingOrder();
        OrderResult filled = new OrderResult(true, "b1", o.getClientOrderId(), "FILLED",
            BigDecimal.valueOf(1.0), BigDecimal.valueOf(100.5), "{}", null, List.of());

        Order result = service.recordPlacementResult(o, filled);

        assertThat(result.getStatus()).isEqualTo(OrderStatus.FILLED);
        verify(orderRepo, never()).findById(any());
    }

    @Test
    @DisplayName("recordPlacementResult: an illegal transition is still an error, not mistaken for a lost race")
    void recordPlacementResult_illegalTransition_stillThrows() {
        Order o = newOrder(); // still CREATED: CREATED -> FILLED is illegal
        OrderResult filled = new OrderResult(true, "b1", o.getClientOrderId(), "FILLED",
            BigDecimal.valueOf(1.0), BigDecimal.valueOf(100.5), "{}", null, List.of());

        assertThatThrownBy(() -> service.recordPlacementResult(o, filled))
            .isInstanceOf(IllegalStateException.class)
            .isNotInstanceOf(OrderService.StatusRaceLostException.class);
    }
}
