package com.victor.appointmentmanager.api.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.Optional;

/**
 * El subject del token es siempre el userId (no el email), para permitir resolver
 * al usuario autenticado en cada request con una única búsqueda por id.
 */
@Component
public class JwtService {

    public static final String SESSION_ID_CLAIM = "sid";

    private final SecretKey signingKey;
    private final long expirationMillis;

    public JwtService(@Value("${app.jwt.secret}") String secret,
                       @Value("${app.jwt.expiration}") long expirationMillis) {
        this.signingKey = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        this.expirationMillis = expirationMillis;
    }

    public String generateToken(AuthenticatedUser user, String sessionId) {
        Instant now = Instant.now();
        Instant expiry = now.plusMillis(expirationMillis);

        return Jwts.builder()
                .subject(user.getUserId().toString())
                .claim("email", user.getUsername())
                .claim("businessId", user.getBusinessId())
                .claim("role", user.getRole().name())
                .claim(SESSION_ID_CLAIM, sessionId)
                .issuedAt(Date.from(now))
                .expiration(Date.from(expiry))
                .signWith(signingKey)
                .compact();
    }

    public long getExpirationMillis() {
        return expirationMillis;
    }

    public Optional<Claims> parseClaims(String token) {
        try {
            Claims claims = Jwts.parser()
                    .verifyWith(signingKey)
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();
            return Optional.of(claims);
        } catch (JwtException | IllegalArgumentException ex) {
            return Optional.empty();
        }
    }

    /**
     * True solo si el token tiene firma válida y su única falla es haber expirado (jjwt verifica la
     * firma antes que la expiración). Permite distinguir "expiró" de "inválido" sin confiar en tokens ajenos.
     */
    public boolean isExpired(String token) {
        try {
            Jwts.parser().verifyWith(signingKey).build().parseSignedClaims(token);
            return false;
        } catch (ExpiredJwtException ex) {
            return true;
        } catch (JwtException | IllegalArgumentException ex) {
            return false;
        }
    }

    public Optional<String> extractSessionId(String token) {
        return parseClaims(token).flatMap(JwtService::sessionIdOf);
    }

    /** Empty si el claim "sid" falta, está en blanco o no es un String (nunca lanza). */
    public static Optional<String> sessionIdOf(Claims claims) {
        Object sid = claims.get(SESSION_ID_CLAIM);
        return sid instanceof String value && !value.isBlank() ? Optional.of(value) : Optional.empty();
    }

    public Optional<Long> extractUserId(String token) {
        return parseClaims(token).map(claims -> Long.valueOf(claims.getSubject()));
    }

}
