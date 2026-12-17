package com.tradevision.controller;

import com.tradevision.model.User;
import com.tradevision.repository.UserRepository;
import com.tradevision.service.AdminConsoleService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AdminConsoleControllerTest {

    @Mock AdminConsoleService console;
    @Mock UserRepository userRepo;
    @InjectMocks AdminConsoleController controller;

    @Test
    void anOrdinaryUserGetsNothingAndCanChangeNothing() {
        when(userRepo.findById("u1")).thenReturn(Optional.of(new User()));

        assertThat(controller.users("u1", "", "ALL", 0).getStatusCode().value()).isEqualTo(403);
        assertThat(controller.user("u1", "u2").getStatusCode().value()).isEqualTo(403);
        assertThat(controller.blocked("u1", "u2", true).getStatusCode().value()).isEqualTo(403);
        assertThat(controller.signOut("u1", "u2").getStatusCode().value()).isEqualTo(403);
        assertThat(controller.performance("u1", 24, "p95", 0).getStatusCode().value()).isEqualTo(403);
        assertThat(controller.system(null).getStatusCode().value()).isEqualTo(403);
        verifyNoInteractions(console);
    }
}
