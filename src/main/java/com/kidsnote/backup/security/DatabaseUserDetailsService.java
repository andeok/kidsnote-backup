package com.kidsnote.backup.security;

import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;

import com.kidsnote.backup.domain.User;
import com.kidsnote.backup.repository.UserRepository;

/**
 * {@link UserDetailsService} backed ONLY by the {@code users} table
 * (AGENTS.md 1.2): service-account authentication never touches kidsnote
 * credentials. Password verification is done exclusively by the
 * {@code BCryptPasswordEncoder} bean via the {@code DaoAuthenticationProvider}.
 *
 * <p>The {@link UsernameNotFoundException} message is static and does not
 * echo the looked-up username.</p>
 */
@Service
public class DatabaseUserDetailsService implements UserDetailsService {

    private final UserRepository userRepository;

    public DatabaseUserDetailsService(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    @Override
    public UserDetails loadUserByUsername(String username) throws UsernameNotFoundException {
        User user = userRepository.findByUsername(username)
                .orElseThrow(() -> new UsernameNotFoundException("Unknown service account"));
        return new AuthenticatedUser(user.userId(), user.username(), user.passwordHash(), user.role());
    }
}
