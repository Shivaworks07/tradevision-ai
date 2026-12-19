package com.tradevision.service;

import com.tradevision.config.StartupState;
import com.tradevision.dto.ApiResponse;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StockBotSafetyTest {

    private final DistributedRateLimitService limits = mock(DistributedRateLimitService.class);
    private final AuthService auth = mock(AuthService.class);
    private final StartupState startup = new StartupState();
    private final StockBotSafety safety = new StockBotSafety(limits, auth, startup);

    @Test
    void signInsAreLimitedPerUserOver15Minutes() {
        when(limits.allow(eq("stock_bot_signin_by_user"), eq("u1:connect"), eq(5), eq(900L))).thenReturn(true, false);
        safety.checkConnectRate("u1");
        assertThatThrownBy(() -> safety.checkConnectRate("u1"))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("Wait 15 minutes");

        when(limits.allow(eq("stock_bot_signin_by_user"), eq("u1:check"), eq(10), eq(900L))).thenReturn(false);
        assertThatThrownBy(() -> safety.checkSignInCheckRate("u1")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void theLiveCodeHasItsOwnPurposeAndMustBeGiven() {
        doReturn(ApiResponse.ok("sent", null)).when(auth).sendStepUpOtp("u1", "STOCK_LIVE_STEPUP");
        safety.sendLiveOtp("u1");
        verify(auth).sendStepUpOtp("u1", "STOCK_LIVE_STEPUP");

        assertThatThrownBy(() -> safety.verifyLiveOtp("u1", " ")).hasMessageContaining("code we sent");
        verify(auth, never()).verifyStepUpOtp(anyString(), anyString(), any());
        safety.verifyLiveOtp("u1", " 123456 ");
        verify(auth).verifyStepUpOtp("u1", "STOCK_LIVE_STEPUP", "123456");
    }

    @Test
    void aFailedSendIsReported() {
        doReturn(ApiResponse.error("No verified email")).when(auth).sendStepUpOtp("u1", "STOCK_LIVE_STEPUP");
        assertThatThrownBy(() -> safety.sendLiveOtp("u1")).hasMessage("No verified email");
    }

    @Test
    void liveBuysFollowTheAccountIndexCheck() {
        assertThat(safety.liveBuysAllowed()).isFalse();
        startup.markStockBotIndexesResult(true);
        assertThat(safety.liveBuysAllowed()).isTrue();
    }
}
