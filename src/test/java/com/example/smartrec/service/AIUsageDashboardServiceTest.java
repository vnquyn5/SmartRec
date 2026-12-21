package com.example.smartrec.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import com.example.smartrec.entity.User;
import com.example.smartrec.exception.BusinessException;
import com.example.smartrec.repository.AiUsageRepository;
import com.example.smartrec.repository.UserRepository;

@ExtendWith(MockitoExtension.class)
class AIUsageDashboardServiceTest {
    @Mock AiUsageRepository usageRepository;
    @Mock UserRepository userRepository;

    private AIUsageDashboardService service;

    @BeforeEach
    void setUp() {
        service = new AIUsageDashboardService(usageRepository, userRepository);
    }

    @AfterEach
    void clearSecurityContext() {
        org.springframework.security.core.context.SecurityContextHolder.clearContext();
    }

    @Test
    void dashboardQueriesOnlyAuthenticatedUsersWorkspace() {
        UUID ownerId = UUID.randomUUID();
        var authentication = new UsernamePasswordAuthenticationToken(
                "owner@example.invalid", null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(authentication);
        when(userRepository.findByEmail("owner@example.invalid"))
                .thenReturn(Optional.of(User.builder().id(ownerId).build()));
        when(usageRepository.findDashboardEntriesByWorkspaceId(ownerId)).thenReturn(List.of());

        assertEquals(List.of(), service.getCurrentUserUsage());
        verify(usageRepository).findDashboardEntriesByWorkspaceId(ownerId);
    }

    @Test
    void guestCannotReadUsageDashboard() {
        var authentication = new UsernamePasswordAuthenticationToken(
                "guest:share", null, List.of(new SimpleGrantedAuthority("ROLE_GUEST")));
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(authentication);

        assertThrows(BusinessException.class, service::getCurrentUserUsage);
        verify(userRepository, never()).findByEmail("guest:share");
        verify(usageRepository, never()).findDashboardEntriesByWorkspaceId(org.mockito.ArgumentMatchers.any(UUID.class));
    }
}
