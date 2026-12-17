package com.tradevision.controller;

import com.tradevision.dto.ApiResponse;
import com.tradevision.repository.UserRepository;
import com.tradevision.service.AdminConsoleService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.function.Supplier;

/** The admin screens' API. Every list is 20 to a page. */
@RestController
@RequestMapping("/api/admin/console")
@RequiredArgsConstructor
public class AdminConsoleController {

    private final AdminConsoleService console;
    private final UserRepository userRepo;

    @GetMapping("/user-stats")
    public ResponseEntity<?> userStats(@AuthenticationPrincipal String adminId) {
        return forAdmin(adminId, console::userStats);
    }

    @GetMapping("/users")
    public ResponseEntity<?> users(@AuthenticationPrincipal String adminId,
                                   @RequestParam(defaultValue = "") String search,
                                   @RequestParam(defaultValue = "ALL") String filter,
                                   @RequestParam(defaultValue = "0") int page) {
        return forAdmin(adminId, () -> console.users(search, filter, page));
    }

    @GetMapping("/users/{id}")
    public ResponseEntity<?> user(@AuthenticationPrincipal String adminId, @PathVariable String id) {
        return forAdmin(adminId, () -> console.user(id));
    }

    @PostMapping("/users/{id}/sign-out")
    public ResponseEntity<?> signOut(@AuthenticationPrincipal String adminId, @PathVariable String id) {
        return forAdmin(adminId, () -> { console.signOut(adminId, id); return "Signed out."; });
    }

    @PostMapping("/users/{id}/blocked")
    public ResponseEntity<?> blocked(@AuthenticationPrincipal String adminId, @PathVariable String id,
                                     @RequestParam boolean value) {
        return forAdmin(adminId, () -> { console.setBlocked(adminId, id, value); return value ? "Blocked." : "Unblocked."; });
    }

    @GetMapping("/performance")
    public ResponseEntity<?> performance(@AuthenticationPrincipal String adminId,
                                         @RequestParam(defaultValue = "24") int hours,
                                         @RequestParam(defaultValue = "p95") String sort,
                                         @RequestParam(defaultValue = "0") int page) {
        return forAdmin(adminId, () -> console.performance(hours, sort, page));
    }

    @GetMapping("/errors")
    public ResponseEntity<?> errors(@AuthenticationPrincipal String adminId, @RequestParam(defaultValue = "0") int page) {
        return forAdmin(adminId, () -> console.errors(page));
    }

    @GetMapping("/incidents")
    public ResponseEntity<?> incidents(@AuthenticationPrincipal String adminId,
                                       @RequestParam(defaultValue = "true") boolean openOnly,
                                       @RequestParam(defaultValue = "0") int page) {
        return forAdmin(adminId, () -> console.incidents(openOnly, page));
    }

    @GetMapping("/actions")
    public ResponseEntity<?> actions(@AuthenticationPrincipal String adminId, @RequestParam(defaultValue = "0") int page) {
        return forAdmin(adminId, () -> console.actions(page));
    }

    @GetMapping("/system")
    public ResponseEntity<?> system(@AuthenticationPrincipal String adminId) {
        return forAdmin(adminId, console::system);
    }

    private ResponseEntity<?> forAdmin(String adminId, Supplier<Object> work) {
        boolean admin = adminId != null && userRepo.findById(adminId).map(u -> "ADMIN".equals(u.getRole())).orElse(false);
        if (!admin) return ResponseEntity.status(403).body(ApiResponse.error("Admin access required."));
        try {
            return ResponseEntity.ok(ApiResponse.ok("OK", work.get()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(404).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(409).body(ApiResponse.error(e.getMessage()));
        }
    }
}
