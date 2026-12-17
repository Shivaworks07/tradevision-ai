package com.tradevision.service;

import com.tradevision.dto.ApiResponse;
import com.tradevision.model.User;
import com.tradevision.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AdminAccountServiceTest {

    @Mock UserRepository userRepo;
    @Mock AuthService authService;

    private AdminAccountService service(String email, String password) {
        var service = new AdminAccountService(userRepo, authService);
        ReflectionTestUtils.setField(service, "adminEmail", email);
        ReflectionTestUtils.setField(service, "adminPassword", password);
        return service;
    }

    @Test
    void offWhenUnsetOrPasswordTooShort() {
        assertThat(service("", "").login("", "", null, "c").isSuccess()).isFalse();
        assertThat(service("a@x.com", "short").login("a@x.com", "short", null, "c").isSuccess()).isFalse();
        verifyNoInteractions(userRepo, authService);
    }

    @Test
    void wrongEmailOrPasswordIsRefusedAndSendsNoCode() {
        var service = service("a@x.com", "correct-horse-battery");
        assertThat(service.login("a@x.com", "correct-horse-batterx", null, "c").isSuccess()).isFalse();
        assertThat(service.login("b@x.com", "correct-horse-battery", null, "c").isSuccess()).isFalse();
        assertThat(service.login(null, null, null, "c").isSuccess()).isFalse();
        // A code with the wrong password is refused before the code is even looked at.
        assertThat(service.login("a@x.com", "wrong-password-here", "123456", "c").isSuccess()).isFalse();
        verifyNoInteractions(userRepo, authService);
    }

    @Test
    void rightPasswordWithoutCodeOnlySendsACode() {
        doReturn(ApiResponse.ok("OTP sent")).when(authService).sendOtp("a@x.com", "ADMIN_LOGIN", "c", null);

        var result = service("a@x.com", "correct-horse-battery").login("a@x.com", "correct-horse-battery", null, "c");

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getData()).isEqualTo(java.util.Map.of("codeRequired", true));
        verify(authService, never()).issueSession(any());
        verifyNoInteractions(userRepo);
    }

    @Test
    void wrongCodeStartsNoSession() {
        when(authService.verifyCode("a@x.com", "ADMIN_LOGIN", "000000", "c")).thenReturn("Invalid OTP. Please check and try again.");

        var result = service("a@x.com", "correct-horse-battery").login("a@x.com", "correct-horse-battery", "000000", "c");

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getMessage()).contains("Invalid OTP");
        verify(authService, never()).issueSession(any());
    }

    @Test
    void rightPasswordAndCodeMakeAnUnblockedAdminAndStartASession() {
        User existing = new User();
        existing.setEmail("a@x.com");
        existing.setBlocked(true);
        when(authService.verifyCode("a@x.com", "ADMIN_LOGIN", "123456", "c")).thenReturn(null);
        when(userRepo.findByEmail("a@x.com")).thenReturn(Optional.of(existing));
        when(userRepo.save(any(User.class))).thenAnswer(i -> i.getArgument(0));
        doReturn(ApiResponse.ok("Authenticated.")).when(authService).issueSession(any());

        assertThat(service("A@x.com ", "correct-horse-battery").login(" a@X.com", "correct-horse-battery", "123456", "c").isSuccess()).isTrue();

        ArgumentCaptor<User> saved = ArgumentCaptor.forClass(User.class);
        verify(authService).issueSession(saved.capture());
        assertThat(saved.getValue().getRole()).isEqualTo("ADMIN");
        assertThat(saved.getValue().isBlocked()).isFalse();
    }

    @Test
    void isPasswordAdminOnlyForTheConfiguredEmailWhenEnabled() {
        assertThat(service("a@x.com", "correct-horse-battery").isPasswordAdmin(" A@X.com")).isTrue();
        assertThat(service("a@x.com", "correct-horse-battery").isPasswordAdmin("b@x.com")).isFalse();
        assertThat(service("a@x.com", "short").isPasswordAdmin("a@x.com")).isFalse();
        assertThat(service("a@x.com", "correct-horse-battery").isPasswordAdmin(null)).isFalse();
    }
}
