package com.kidsnote.backup.security;

import java.util.Collection;
import java.util.List;

import org.springframework.security.core.CredentialsContainer;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

import com.kidsnote.backup.domain.UserRole;

/**
 * {@link UserDetails} principal for a service account ({@code users} table
 * ONLY — AGENTS.md 1.2: kidsnote credentials are never part of this object).
 *
 * <p>SECURITY (AGENTS.md 1.1): {@code passwordHash} is a BCrypt hash; it is
 * kept in memory for the {@code DaoAuthenticationProvider} check but is masked
 * as {@code ***} in {@link #toString()} and never logged. It implements
 * {@link CredentialsContainer} so the {@code ProviderManager} erases it right
 * after a successful authentication — the BCrypt hash then does not linger in
 * the {@code HttpSession}-stored security context.</p>
 */
public final class AuthenticatedUser implements UserDetails, CredentialsContainer {

    private final long userId;
    private final String username;
    private String passwordHash;
    private final UserRole role;
    private final List<GrantedAuthority> authorities;

    public AuthenticatedUser(long userId, String username, String passwordHash, UserRole role) {
        this.userId = userId;
        this.username = username;
        this.passwordHash = passwordHash;
        this.role = role;
        this.authorities = List.of(new SimpleGrantedAuthority("ROLE_" + role.name()));
    }

    public long getUserId() {
        return userId;
    }

    public UserRole getRole() {
        return role;
    }

    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
        return authorities;
    }

    @Override
    public String getPassword() {
        return passwordHash;
    }

    @Override
    public String getUsername() {
        return username;
    }

    /** Erases the BCrypt hash after authentication (L-2). */
    @Override
    public void eraseCredentials() {
        this.passwordHash = null;
    }

    @Override
    public String toString() {
        return "AuthenticatedUser[userId=" + userId + ", username=" + username + ", passwordHash=***, role=" + role
                + "]";
    }
}
