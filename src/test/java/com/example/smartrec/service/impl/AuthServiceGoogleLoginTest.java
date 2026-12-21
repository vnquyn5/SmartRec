package com.example.smartrec.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;

import com.example.smartrec.entity.RefreshToken;
import com.example.smartrec.entity.User;
import com.example.smartrec.exception.BusinessException;
import com.example.smartrec.model.dto.AuthResponse;
import com.example.smartrec.model.dto.GoogleLoginRequest;
import com.example.smartrec.repository.UserRepository;
import com.example.smartrec.service.GoogleTokenService;
import com.example.smartrec.service.JwtService;
import com.example.smartrec.service.RefreshTokenService;
import com.google.api.client.googleapis.auth.oauth2.GoogleIdToken;

class AuthServiceGoogleLoginTest {

    @Test
    void convertsVerifiedGoogleIdentityToSmartRecSession() {
        UserRepository userRepository = mock(UserRepository.class);
        PasswordEncoder passwordEncoder = mock(PasswordEncoder.class);
        JwtService jwtService = mock(JwtService.class);
        GoogleTokenService googleTokenService = mock(GoogleTokenService.class);
        RefreshTokenService refreshTokenService = mock(RefreshTokenService.class);
        AuthServiceImpl service = new AuthServiceImpl(
                userRepository, passwordEncoder, jwtService, googleTokenService, refreshTokenService);

        UUID userId = UUID.randomUUID();
        User user = mock(User.class);
        when(user.getIs_active()).thenReturn(true);
        when(user.getId()).thenReturn(userId);
        when(user.getEmail()).thenReturn("member@example.com");
        when(user.getFull_name()).thenReturn("SmartRec Member");
        when(user.getAvatar_url()).thenReturn("https://example.com/avatar.png");

        GoogleIdToken.Payload payload = new GoogleIdToken.Payload();
        payload.setSubject("google-subject");
        payload.setEmail("member@example.com");
        payload.setEmailVerified(true);
        payload.set("name", "SmartRec Member");
        payload.set("picture", "https://example.com/avatar.png");
        when(googleTokenService.verify("signed-id-token")).thenReturn(payload);
        when(userRepository.findByProviderId("google-subject")).thenReturn(Optional.of(user));
        when(userRepository.save(user)).thenReturn(user);
        when(jwtService.generateToken(user)).thenReturn("smartrec-access-token");
        RefreshToken refreshToken = mock(RefreshToken.class);
        when(refreshToken.getToken()).thenReturn("smartrec-refresh-token");
        when(refreshTokenService.create(user)).thenReturn(refreshToken);

        GoogleLoginRequest request = new GoogleLoginRequest();
        request.setIdToken("signed-id-token");
        AuthResponse response = service.googleLogin(request);

        assertEquals("SUCCESS", response.getStatus());
        assertEquals("Bearer", response.getTokenType());
        assertEquals("smartrec-access-token", response.getAccessToken());
        assertEquals("smartrec-refresh-token", response.getRefreshToken());
        assertEquals(userId, response.getUser().getId());
        assertEquals("member@example.com", response.getUser().getEmail());
        assertEquals("SmartRec Member", response.getUser().getFullName());
    }

    @Test
    void refusesUnverifiedGoogleEmailBeforeCreatingSmartRecSession() {
        UserRepository userRepository = mock(UserRepository.class);
        GoogleTokenService googleTokenService = mock(GoogleTokenService.class);
        JwtService jwtService = mock(JwtService.class);
        RefreshTokenService refreshTokenService = mock(RefreshTokenService.class);
        AuthServiceImpl service = new AuthServiceImpl(
                userRepository,
                mock(PasswordEncoder.class),
                jwtService,
                googleTokenService,
                refreshTokenService);

        GoogleIdToken.Payload payload = new GoogleIdToken.Payload();
        payload.setSubject("google-subject");
        payload.setEmail("member@example.com");
        payload.setEmailVerified(false);
        when(googleTokenService.verify("signed-id-token")).thenReturn(payload);
        GoogleLoginRequest request = new GoogleLoginRequest();
        request.setIdToken("signed-id-token");

        assertThrows(BusinessException.class, () -> service.googleLogin(request));
        verify(userRepository, never()).findByProviderId("google-subject");
        verify(jwtService, never()).generateToken(org.mockito.ArgumentMatchers.any(User.class));
        verify(refreshTokenService, never()).create(org.mockito.ArgumentMatchers.any(User.class));
    }
}
