package com.example.smartrec.service.impl;

import com.example.smartrec.entity.User;
import com.example.smartrec.service.JwtService;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.UUID;
import java.util.function.Function;

@Service
public class JwtServiceImpl implements JwtService {

    private final SecretKey secretKey;
    private final long expiration;
    private final long refreshExpiration;

    public JwtServiceImpl(
            @Value("${jwt.secret}") String secret,
            @Value("${jwt.expiration}") long expiration,
            @Value("${jwt.refresh-expiration}") long refreshExpiration) {

        this.secretKey = Keys.hmacShaKeyFor(
                secret.getBytes(StandardCharsets.UTF_8)
        );

        this.expiration = expiration;
        this.refreshExpiration = refreshExpiration;
    }

    @Override
    public String generateToken(User user) {

        Date now = new Date();

        Date expirationDate = new Date(
                now.getTime() + expiration
        );

        String subject = user.getEmail() != null
                ? user.getEmail()
                : user.getPhone();

        return Jwts.builder()
                .setSubject(subject)
                .claim("userId", user.getId().toString())
                .claim("fullName", user.getFull_name())
                .claim("tokenVersion", user.getToken_version())
                .claim("type", "access")
                .setIssuedAt(now)
                .setExpiration(expirationDate)
                .signWith(secretKey)
                .compact();
    }

    @Override
    public String extractEmail(String token) {

        return extractClaim(
                token,
                claims -> claims.getSubject()
        );
    }

    @Override
    public boolean isTokenValid(String token, User user) {

        String subject = extractEmail(token);

        String expectedSubject = user.getEmail() != null
                ? user.getEmail()
                : user.getPhone();

        Number tokenVersion = extractClaim(
                token,
                claims -> (Number) claims.get("tokenVersion")
        );

        return subject.equals(expectedSubject)
                && tokenVersion != null
                && user.getToken_version() != null
                && tokenVersion.longValue() == user.getToken_version().longValue()
                && !isTokenExpired(token);
    }

    private boolean isTokenExpired(String token) {

        Date expirationDate = extractClaim(
                token,
                claims -> claims.getExpiration()
        );

        return expirationDate.before(new Date());
    }

    private <T> T extractClaim(
            String token,
            Function<Claims, T> claimsResolver) {

        Claims claims = Jwts.parserBuilder()
                .setSigningKey(secretKey)
                .build()
                .parseClaimsJws(token)
                .getBody();

        return claimsResolver.apply(claims);
    }

    @Override
    public boolean isRefreshTokenValid(String token, User user) {

        String subject = extractEmail(token);

        String expectedSubject = user.getEmail() != null
                ? user.getEmail()
                : user.getPhone();

        String tokenType = extractClaim(
                token,
                claims -> claims.get("type", String.class)
        );

        Number tokenVersion = extractClaim(
                token,
                claims -> (Number) claims.get("tokenVersion")
        );

        return subject.equals(expectedSubject)
                && "refresh".equals(tokenType)
                && tokenVersion != null
                && user.getToken_version() != null
                && tokenVersion.longValue() == user.getToken_version().longValue()
                && !isTokenExpired(token);
    }

    @Override
    public String generateRefreshToken(User user) {

        Date now = new Date();

        Date expirationDate = new Date(
                now.getTime() + refreshExpiration
        );

        String subject = user.getEmail() != null
                ? user.getEmail()
                : user.getPhone();

        return Jwts.builder()
                .setSubject(subject)
                .claim("userId", user.getId().toString())
                .claim("tokenVersion", user.getToken_version())
                .claim("type", "refresh")
                .claim("jti", UUID.randomUUID().toString())
                .setIssuedAt(now)
                .setExpiration(expirationDate)
                .signWith(secretKey)
                .compact();
    }
}
