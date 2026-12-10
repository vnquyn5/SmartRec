package com.example.smartrec.service;

import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.example.smartrec.entity.User;
import com.example.smartrec.exception.BusinessException;
import com.example.smartrec.model.dto.AiUsageDashboardEntry;
import com.example.smartrec.repository.AiUsageRepository;
import com.example.smartrec.repository.UserRepository;

import lombok.RequiredArgsConstructor;

/** Reads real usage telemetry for meetings in the authenticated user's workspace. */
@Service
@RequiredArgsConstructor
public class AIUsageDashboardService {
    private final AiUsageRepository aiUsageRepository;
    private final UserRepository userRepository;

    @Transactional(readOnly = true)
    public List<AiUsageDashboardEntry> getCurrentUserUsage() {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            throw new BusinessException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Yêu cầu đăng nhập");
        }
        if (authentication.getAuthorities().stream().anyMatch(authority ->
                "ROLE_GUEST".equals(authority.getAuthority()))) {
            throw new BusinessException(HttpStatus.FORBIDDEN, "AI_USAGE_ACCESS_DENIED",
                    "Tài khoản khách không có quyền xem AI Usage");
        }

        String principal = authentication.getName();
        if (principal == null || principal.isBlank()) {
            throw unauthorized();
        }
        User user = resolveUser(principal);
        return aiUsageRepository.findDashboardEntriesByWorkspaceId(user.getId());
    }

    private User resolveUser(String principal) {
        try {
            UUID userId = UUID.fromString(principal);
            return userRepository.findById(userId).orElseThrow(() -> unauthorized());
        } catch (IllegalArgumentException notUserId) {
            return userRepository.findByEmail(principal)
                    .or(() -> userRepository.findByPhone(principal))
                    .orElseThrow(() -> unauthorized());
        }
    }

    private BusinessException unauthorized() {
        return new BusinessException(HttpStatus.UNAUTHORIZED, "USER_NOT_FOUND", "Không tìm thấy người dùng đăng nhập");
    }
}
