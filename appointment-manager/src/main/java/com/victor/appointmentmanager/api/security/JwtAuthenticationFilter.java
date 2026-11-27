package com.victor.appointmentmanager.api.security;

import com.victor.appointmentmanager.api.modules.users.entity.User;
import com.victor.appointmentmanager.api.modules.users.repository.UserRepository;
import io.jsonwebtoken.Claims;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Optional;

/**
 * Si no hay token o es inválido, simplemente no establece Authentication y continúa la cadena:
 * las rutas públicas siguen funcionando, y las protegidas terminan siendo rechazadas más adelante
 * por el AuthenticationEntryPoint configurado en Spring Security (401).
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private static final String BEARER_PREFIX = "Bearer ";

    private final JwtService jwtService;
    private final UserRepository userRepository;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                     FilterChain filterChain) throws ServletException, IOException {
        String authorizationHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
        boolean headerPresent = authorizationHeader != null && authorizationHeader.startsWith(BEARER_PREFIX);
        boolean authenticationResolved = false;

        if (headerPresent && SecurityContextHolder.getContext().getAuthentication() == null) {
            String token = authorizationHeader.substring(BEARER_PREFIX.length());
            AuthErrorCode failure = authenticate(token, request);
            authenticationResolved = failure == null;
            if (failure != null) {
                request.setAttribute(AppAuthenticationEntryPoint.AUTH_ERROR_CODE_ATTRIBUTE, failure);
            }
        }

        // TEMP (MVP3 Fase 3 - diagnóstico bug 401 en POST /messages): nunca loggea el token ni el
        // secreto, solo método/ruta/booleans. Remover una vez confirmada la causa en producción.
        if (log.isDebugEnabled()) {
            log.debug("JWT filter: method={} path={} headerPresent={} authenticationResolved={}",
                    request.getMethod(), request.getRequestURI(), headerPresent, authenticationResolved);
        }

        filterChain.doFilter(request, response);
    }

    /**
     * Devuelve null si la autenticación quedó establecida, o la causa del rechazo. Un JWT sin "sid" se
     * trata como inválido: solo los tokens emitidos con la política de sesión única son aceptados.
     */
    private AuthErrorCode authenticate(String token, HttpServletRequest request) {
        Optional<Claims> claims = jwtService.parseClaims(token);
        if (claims.isEmpty()) {
            return jwtService.isExpired(token) ? AuthErrorCode.TOKEN_EXPIRED : AuthErrorCode.TOKEN_INVALID;
        }

        Long userId;
        try {
            userId = Long.valueOf(claims.get().getSubject());
        } catch (NumberFormatException ex) {
            return AuthErrorCode.TOKEN_INVALID;
        }
        String tokenSessionId = JwtService.sessionIdOf(claims.get()).orElse(null);
        if (tokenSessionId == null) {
            return AuthErrorCode.TOKEN_INVALID;
        }

        Optional<User> user = userRepository.findByIdAndActiveTrue(userId);
        if (user.isEmpty()) {
            return userRepository.existsById(userId) ? AuthErrorCode.USER_DISABLED : AuthErrorCode.TOKEN_INVALID;
        }

        // Un negocio desactivado después del login invalida los tokens ya emitidos (no solo el login nuevo).
        if (!Boolean.TRUE.equals(user.get().getBusiness().getActive())) {
            return AuthErrorCode.BUSINESS_DISABLED;
        }

        String currentSessionId = user.get().getCurrentSessionId();
        if (currentSessionId == null || !MessageDigest.isEqual(
                currentSessionId.getBytes(StandardCharsets.UTF_8), tokenSessionId.getBytes(StandardCharsets.UTF_8))) {
            return AuthErrorCode.SESSION_REPLACED;
        }

        AuthenticatedUser principal = AppUserDetailsService.toAuthenticatedUser(user.get());
        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities());
        authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
        SecurityContextHolder.getContext().setAuthentication(authentication);
        return null;
    }

}
