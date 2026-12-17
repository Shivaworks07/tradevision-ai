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
        assertThat(service("", "").login("", "").isSuccess()).isFalse();
        assertThat(service("a@x.com", "short").login("a@x.com", "short").isSuccess()).isFalse();
        verifyNoInteractions(userRepo, authService);
    }

    @Test
    void wrongEmailOrPasswordIsRefused() {
        var service = service("a@x.com", "correct-horse-battery");
        assertThat(service.login("a@x.com", "correct-horse-batterx").isSuccess()).isFalse();
        assertThat(service.login("b@x.com", "correct-horse-battery").isSuccess()).isFalse();
        assertThat(service.login(null, null).isSuccess()).isFalse();
        verifyNoInteractions(userRepo, authService);
    }

    @Test
    void rightCredentialsMakeAnUnblockedAdminAndStartASession() {
        User existing = new User();
        existing.setEmail("a@x.com");
        existing.setBlocked(true);
        when(userRepo.findByEmail("a@x.com")).thenReturn(Optional.of(existing));
        when(userRepo.save(any(User.class))).thenAnswer(i -> i.getArgument(0));
        doReturn(ApiResponse.ok("Authenticated.")).when(authService).issueSession(any());

        assertThat(service("A@x.com ", "correct-horse-battery").login(" a@X.com", "correct-horse-battery").isSuccess()).isTrue();

        ArgumentCaptor<User> saved = ArgumentCaptor.forClass(User.class);
        verify(authService).issueSession(saved.capture());
        assertThat(saved.getValue().getRole()).isEqualTo("ADMIN");
        assertThat(saved.getValue().isBlocked()).isFalse();
    }
}
