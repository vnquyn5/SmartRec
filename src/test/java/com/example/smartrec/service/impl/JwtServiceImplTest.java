package com.example.smartrec.service.impl;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.example.smartrec.entity.User;

class JwtServiceImplTest {

    private final JwtServiceImpl jwtService = new JwtServiceImpl(
            "runtime-test-secret-key-that-is-long-enough",
            60_000L,
            604_800_000L);

    @Test
    void validatesAccessTokenWithLongTokenVersionClaim() {
        User user = testUser(0L);
        String token = jwtService.generateToken(user);

        assertTrue(jwtService.isTokenValid(token, user));
        assertFalse(jwtService.isTokenValid(token, testUser(1L)));
    }

    @Test
    void validatesRefreshTokenWithLongTokenVersionClaim() {
        User user = testUser(0L);
        String token = jwtService.generateRefreshToken(user);

        assertTrue(jwtService.isRefreshTokenValid(token, user));
        assertFalse(jwtService.isRefreshTokenValid(token, testUser(1L)));
    }

    @Test
    void generatesDistinctRefreshTokensWithinTheSameSecond() {
        User user = testUser(0L);

        String first = jwtService.generateRefreshToken(user);
        String second = jwtService.generateRefreshToken(user);

        assertFalse(first.equals(second));
        assertTrue(jwtService.isRefreshTokenValid(first, user));
        assertTrue(jwtService.isRefreshTokenValid(second, user));
    }

    private static User testUser(Long tokenVersion) {
        return User.builder()
                .id(UUID.randomUUID())
                .email("runtime-check@smartrec.test")
                .full_name("Runtime Check")
                .token_version(tokenVersion)
                .build();
    }
}
