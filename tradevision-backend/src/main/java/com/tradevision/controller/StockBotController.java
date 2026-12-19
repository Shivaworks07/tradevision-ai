package com.tradevision.controller;

import com.tradevision.dto.ApiResponse;
import com.tradevision.service.StockBotService;
import com.tradevision.service.angelone.AngelOneException;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.function.Supplier;

/**
 * The stock bot screen: the Angel One connection, paper or live mode, the bot's limits and its
 * trades. Every endpoint acts on the signed-in user's own bot only.
 */
@RestController
@RequestMapping("/api/stock-bot")
@RequiredArgsConstructor
public class StockBotController {

    private final StockBotService bot;

    @GetMapping
    public ResponseEntity<?> view(@AuthenticationPrincipal String userId) {
        return ResponseEntity.ok(ApiResponse.ok("OK", bot.view(userId)));
    }

    @PostMapping("/connect")
    public ResponseEntity<?> connect(@AuthenticationPrincipal String userId,
                                     @RequestBody StockBotService.ConnectRequest req) {
        return handle("Angel One connected.", () -> { bot.connect(userId, req); return bot.view(userId); });
    }

    @PostMapping("/test")
    public ResponseEntity<?> test(@AuthenticationPrincipal String userId) {
        return handle("Signed in to Angel One.", () -> bot.test(userId));
    }

    @PostMapping("/live/request-otp")
    public ResponseEntity<?> requestLiveOtp(@AuthenticationPrincipal String userId) {
        return handle("We sent a code to your email. Enter it with your PIN to turn on live trading.",
            () -> { bot.requestLiveOtp(userId); return null; });
    }

    @PutMapping("/settings")
    public ResponseEntity<?> settings(@AuthenticationPrincipal String userId,
                                      @RequestBody StockBotService.SettingsRequest req) {
        return handle("Saved.", () -> { bot.updateSettings(userId, req); return bot.view(userId); });
    }

    @DeleteMapping("/connect")
    public ResponseEntity<?> disconnect(@AuthenticationPrincipal String userId) {
        return handle("Angel One disconnected.", () -> { bot.disconnect(userId); return bot.view(userId); });
    }

    @PostMapping("/trades/{id}/close")
    public ResponseEntity<?> close(@AuthenticationPrincipal String userId, @PathVariable String id) {
        // A live sell is only "closed" once Angel One confirms it; until then the trade shows as selling.
        java.util.concurrent.atomic.AtomicReference<String> msg = new java.util.concurrent.atomic.AtomicReference<>("Trade closed.");
        return handle(msg, () -> {
            com.tradevision.model.StockBotTrade t = bot.closeManually(userId, id);
            if (!com.tradevision.model.StockBotTrade.CLOSED.equals(t.getStatus())) {
                msg.set(t.getNote() != null ? t.getNote() : "Sell sent to Angel One; waiting for it to fill.");
            }
            return bot.view(userId);
        });
    }

    @PostMapping("/trades/{id}/checked")
    public ResponseEntity<?> checked(@AuthenticationPrincipal String userId, @PathVariable String id) {
        return handle("Marked as checked. The bot follows this trade up again.", () -> { bot.markChecked(userId, id); return bot.view(userId); });
    }

    private ResponseEntity<?> handle(String okMessage, Supplier<Object> action) {
        return handle(new java.util.concurrent.atomic.AtomicReference<>(okMessage), action);
    }

    private ResponseEntity<?> handle(java.util.concurrent.atomic.AtomicReference<String> okMessage, Supplier<Object> action) {
        try {
            Object data = action.get();
            return ResponseEntity.ok(ApiResponse.ok(okMessage.get(), data));
        } catch (IllegalArgumentException | IllegalStateException | AngelOneException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(ApiResponse.error(e.getMessage()));
        }
    }
}
