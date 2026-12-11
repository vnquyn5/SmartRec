package com.example.smartrec.model.dto;

import java.time.Instant;

public record PresignedAccessTokenResponse(
        String token,
        String accessUrl,
        String purpose,
        int expiresIn,
        Instant expiresAt) {
}

