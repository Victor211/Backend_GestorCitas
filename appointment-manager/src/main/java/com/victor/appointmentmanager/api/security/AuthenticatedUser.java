package com.victor.appointmentmanager.api.security;

import com.victor.appointmentmanager.api.modules.users.enums.UserRole;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

import java.util.Collection;
import java.util.List;

public class AuthenticatedUser implements UserDetails {

    private final Long userId;
    private final String email;
    private final String password;
    private final UserRole role;
    private final Long businessId;
    private final boolean active;
    private final String sessionId;

    public AuthenticatedUser(Long userId, String email, String password, UserRole role,
                              Long businessId, boolean active) {
        this(userId, email, password, role, businessId, active, null);
    }

    public AuthenticatedUser(Long userId, String email, String password, UserRole role,
                              Long businessId, boolean active, String sessionId) {
        this.userId = userId;
        this.email = email;
        this.password = password;
        this.role = role;
        this.businessId = businessId;
        this.active = active;
        this.sessionId = sessionId;
    }

    public Long getUserId() {
        return userId;
    }

    public UserRole getRole() {
        return role;
    }

    public Long getBusinessId() {
        return businessId;
    }

    /** sid de la sesión con la que se autenticó la request actual; null si no proviene de un JWT. */
    public String getSessionId() {
        return sessionId;
    }

    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
        return List.of(new SimpleGrantedAuthority("ROLE_" + role.name()));
    }

    @Override
    public String getUsername() {
        return email;
    }

    @Override
    public String getPassword() {
        return password;
    }

    @Override
    public boolean isEnabled() {
        return active;
    }

    @Override
    public boolean isAccountNonExpired() {
        return true;
    }

    @Override
    public boolean isAccountNonLocked() {
        return true;
    }

    @Override
    public boolean isCredentialsNonExpired() {
        return true;
    }

}
