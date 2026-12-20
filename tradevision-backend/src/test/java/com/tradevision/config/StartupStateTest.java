package com.tradevision.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies that isTradingEnabled() requires BOTH conditions -- startup reconciliation
 * succeeding AND every safety-critical index being confirmed -- regardless of which one is
 * reported first. This class has zero external dependencies (no Mongo, no Spring context).
 */
class StartupStateTest {

    @Test
    void defaultsToNotTradingEnabled() {
        var state = new StartupState();
        assertThat(state.isTradingEnabled()).isFalse();
    }

    @Test
    void reconciliationSucceedsButIndexesNeverReported_stillNotEnabled() {
        var state = new StartupState();
        state.markReconciling();
        state.markComplete(true);

        assertThat(state.isTradingEnabled()).isFalse();
    }

    @Test
    void indexesSucceedButReconciliationNeverCompletes_stillNotEnabled() {
        var state = new StartupState();
        state.markCriticalIndexesResult(true);

        assertThat(state.isTradingEnabled()).isFalse();
    }

    @Test
    void bothConditionsSatisfied_regardlessOfOrder_tradingEnabled() {
        var state1 = new StartupState();
        state1.markCriticalIndexesResult(true);
        state1.markReconciling();
        state1.markComplete(true);
        assertThat(state1.isTradingEnabled()).isTrue();

        var state2 = new StartupState();
        state2.markReconciling();
        state2.markComplete(true);
        state2.markCriticalIndexesResult(true);
        assertThat(state2.isTradingEnabled()).isTrue();
    }

    @Test
    @DisplayName("markComplete(false) still reaches RECONCILIATION_FAILED (for observability -- TradingWorkerHealthIndicator still alerts DOWN on it), but isTradingEnabled() is TRUE once the pass has finished running: one failing credential at startup must not disable autonomous trading for every user until restart -- the per-credential block lives in isCredentialTradingEnabled instead")
    void reconciliationFails_stillCompletesTheStartupPass_globallyEnabled() {
        var state = new StartupState();
        state.markCriticalIndexesResult(true);
        state.markReconciling();
        state.markCredentialReconciled("cred-a", false);
        state.markComplete(false);

        assertThat(state.getPhase()).isEqualTo(StartupState.Phase.RECONCILIATION_FAILED);
        assertThat(state.isTradingEnabled()).isTrue();
    }

    @Test
    void indexesFail_evenWithReconciliationOk_notEnabled() {
        var state = new StartupState();
        state.markReconciling();
        state.markComplete(true);
        state.markCriticalIndexesResult(false);

        assertThat(state.isTradingEnabled()).isFalse();
        // Phase itself is unaffected -- this is a deliberately independent flag (see this
        // class's own criticalIndexesOk field javadoc for why).
        assertThat(state.getPhase()).isEqualTo(StartupState.Phase.TRADING_ENABLED);
    }

    /**
     * Verifies the mongoTransactionsSupported flag, which tracks whether this Mongo
     * deployment supports transactions.
     */
    @Test
    void mongoTransactionsSupported_defaultsToFalse() {
        var state = new StartupState();
        assertThat(state.areMongoTransactionsSupported()).isFalse();
    }

    @Test
    void mongoTransactionsSupported_reflectsMarkedResult() {
        var state = new StartupState();
        state.markMongoTransactionsResult(true);
        assertThat(state.areMongoTransactionsSupported()).isTrue();

        state.markMongoTransactionsResult(false);
        assertThat(state.areMongoTransactionsSupported()).isFalse();
    }

    @Test
    void mongoTransactionsSupported_isIndependentOfTradingEnabled() {
        var state = new StartupState();
        state.markCriticalIndexesResult(true);
        state.markReconciling();
        state.markComplete(true);
        // isTradingEnabled() is TRUE even though mongoTransactionsSupported was never marked --
        // confirming this flag deliberately does NOT gate global trading readiness, only
        // authorizeLiveAutoTrade's own separate check (see this class's own field javadoc).
        assertThat(state.isTradingEnabled()).isTrue();
        assertThat(state.areMongoTransactionsSupported()).isFalse();
    }

    // ── Per-credential reconciliation tracking ──────────────────────────────

    @Test
    @DisplayName("isCredentialTradingEnabled is false for every credential before the startup pass has even run, same as the global check")
    void credentialTradingEnabled_beforeStartupPassCompletes_false() {
        var state = new StartupState();
        state.markCriticalIndexesResult(true);

        assertThat(state.isCredentialTradingEnabled("cred1")).isFalse();
    }

    @Test
    @DisplayName("a credential that was never marked failed is enabled once the startup pass completes cleanly")
    void credentialTradingEnabled_neverFailed_true() {
        var state = new StartupState();
        state.markCriticalIndexesResult(true);
        state.markReconciling();
        state.markComplete(true);

        assertThat(state.isCredentialTradingEnabled("cred1")).isTrue();
    }

    @Test
    @DisplayName("one credential's own reconciliation failing blocks ONLY that credential; every other credential stays enabled")
    void credentialTradingEnabled_oneCredentialFails_onlyThatOneBlocked() {
        var state = new StartupState();
        state.markCriticalIndexesResult(true);
        state.markReconciling();
        state.markComplete(false); // one credential (cred1) failed during this pass
        state.markCredentialReconciled("cred1", false);
        state.markCredentialReconciled("cred2", true);

        assertThat(state.isCredentialTradingEnabled("cred1")).isFalse();
        assertThat(state.isCredentialTradingEnabled("cred2")).isTrue();
        // The app-wide gate itself is still open -- only the per-credential check differs.
        assertThat(state.isTradingEnabled()).isTrue();
    }

    @Test
    @DisplayName("a previously-failed credential recovers automatically (no restart) once a later reconciliation attempt for it succeeds")
    void credentialTradingEnabled_recoversAfterLaterSuccess_noRestartNeeded() {
        var state = new StartupState();
        state.markCriticalIndexesResult(true);
        state.markReconciling();
        state.markComplete(false);
        state.markCredentialReconciled("cred1", false);
        assertThat(state.isCredentialTradingEnabled("cred1")).isFalse();

        // A later periodic reconciliation cycle succeeds for cred1 (e.g. the user fixed their
        // API key) -- no markReconciling()/markComplete() call needed, this is a normal 60s
        // periodic cycle, not another startup pass.
        state.markCredentialReconciled("cred1", true);

        assertThat(state.isCredentialTradingEnabled("cred1")).isTrue();
    }

    @Test
    @DisplayName("a credential can also newly fail during a LATER periodic cycle, after having been fine at startup")
    void credentialTradingEnabled_laterFailure_blocksThatCredential() {
        var state = new StartupState();
        state.markCriticalIndexesResult(true);
        state.markReconciling();
        state.markComplete(true); // clean startup, no failures yet
        assertThat(state.isCredentialTradingEnabled("cred1")).isTrue();

        state.markCredentialReconciled("cred1", false); // a later periodic cycle fails for cred1

        assertThat(state.isCredentialTradingEnabled("cred1")).isFalse();
    }

    @Test
    @DisplayName("A startup reconciliation failure clears itself once every failed credential reconciles again -- no restart needed")
    void reconciliationFailure_clearsWhenEveryFailedCredentialReconciles() {
        var state = new StartupState();
        state.markCriticalIndexesResult(true);
        state.markReconciling();
        state.markCredentialReconciled("cred-a", false);
        state.markCredentialReconciled("cred-b", false);
        state.markComplete(false);
        assertThat(state.pausedCredentialCount()).isEqualTo(2);

        state.markCredentialReconciled("cred-a", true);
        assertThat(state.getPhase()).isEqualTo(StartupState.Phase.RECONCILIATION_FAILED);
        assertThat(state.isCredentialTradingEnabled("cred-a")).isTrue();
        assertThat(state.isCredentialTradingEnabled("cred-b")).isFalse();

        state.markCredentialReconciled("cred-b", true);
        assertThat(state.getPhase()).isEqualTo(StartupState.Phase.TRADING_ENABLED);
        assertThat(state.getTradingEnabledAt()).isNotNull();
        assertThat(state.pausedCredentialCount()).isZero();
        assertThat(state.isCredentialTradingEnabled("cred-b")).isTrue();
    }

    @Test
    @DisplayName("A credential reconciling during the startup pass does not end the pass early")
    void credentialReconciledDuringStartup_doesNotSkipThePass() {
        var state = new StartupState();
        state.markReconciling();
        state.markCredentialReconciled("cred-a", true);
        assertThat(state.getPhase()).isEqualTo(StartupState.Phase.RECONCILING);
    }

    @Test
    @DisplayName("If every failed credential already reconciled before the startup pass ends, trading is simply enabled")
    void failedCredentialRecoveredBeforePassEnds_tradingEnabled() {
        var state = new StartupState();
        state.markCriticalIndexesResult(true);
        state.markReconciling();
        state.markCredentialReconciled("cred-a", false);
        state.markCredentialReconciled("cred-a", true);
        state.markComplete(false);
        assertThat(state.getPhase()).isEqualTo(StartupState.Phase.TRADING_ENABLED);
        assertThat(state.isCredentialTradingEnabled("cred-a")).isTrue();
    }

    @Test
    void failedCredentialRemoved_startupFailureClears() {
        StartupState state = new StartupState();
        state.markCriticalIndexesResult(true);
        state.markReconciling();
        state.markCredentialReconciled("dead", false);
        state.markCredentialReconciled("ok", true);
        state.markComplete(false);
        assertThat(state.getPhase()).isEqualTo(StartupState.Phase.RECONCILIATION_FAILED);

        state.retainFailedCredentials(java.util.Set.of("ok")); // "dead" was removed by its owner

        assertThat(state.getPhase()).isEqualTo(StartupState.Phase.TRADING_ENABLED);
        assertThat(state.pausedCredentialCount()).isEqualTo(0);
        assertThat(state.isCredentialTradingEnabled("ok")).isTrue();
    }

    @Test
    void failedCredentialStillReconciled_staysPaused() {
        StartupState state = new StartupState();
        state.markCriticalIndexesResult(true);
        state.markCredentialReconciled("dead", false);
        state.markComplete(false);

        state.retainFailedCredentials(java.util.Set.of("dead"));

        assertThat(state.getPhase()).isEqualTo(StartupState.Phase.RECONCILIATION_FAILED);
        assertThat(state.isCredentialTradingEnabled("dead")).isFalse();
    }
}
