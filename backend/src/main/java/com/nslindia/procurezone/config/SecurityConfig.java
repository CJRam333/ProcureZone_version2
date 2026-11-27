package com.nslindia.procurezone.config;

import java.time.Clock;

import org.springframework.http.HttpMethod;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfigurationSource;

import com.nslindia.procurezone.security.JwtAuthenticationFilter;

// @EnableMethodSecurity enables @PreAuthorize on controller methods.
// All endpoint-level role/permission checks live there — not here.
// This class only configures CORS, CSRF-off, stateless sessions, and the JWT filter.
@Configuration
@EnableWebSecurity
@EnableMethodSecurity(prePostEnabled = true, securedEnabled = true)
@EnableConfigurationProperties(JwtProperties.class)
public class SecurityConfig {

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http,
            JwtAuthenticationFilter jwtAuthenticationFilter,
            CorsConfigurationSource corsConfigurationSource) throws Exception {
        http
                .cors(cors -> cors.configurationSource(corsConfigurationSource))
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/v1/auth/**").permitAll()
                        .requestMatchers("/actuator/health").permitAll()
                        .requestMatchers("/health").permitAll()
                        // Package C: ghosted modules and locked stock writes answer 403 HERE, in the filter
                        // chain, so the answer never depends on the request body (method security
                        // @PreAuthorize runs after request validation, so a malformed body got 400 first).
                        // The @PreAuthorize("denyAll()") on the controllers stays as the second line.
                        .requestMatchers("/api/v1/plant-indents/**").denyAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/plants/**").denyAll()
                        .requestMatchers(HttpMethod.PUT, "/api/v1/plants/**").denyAll()
                        .requestMatchers(HttpMethod.DELETE, "/api/v1/plants/**").denyAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/plant-materials/**").denyAll()
                        .requestMatchers(HttpMethod.PUT, "/api/v1/plant-materials/**").denyAll()
                        .requestMatchers(HttpMethod.DELETE, "/api/v1/plant-materials/**").denyAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/indents/*/hold", "/api/v1/indents/*/resume").denyAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/inventory/adjustment").denyAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/company-location-materials/**").denyAll()
                        .requestMatchers(HttpMethod.PUT, "/api/v1/company-location-materials/**").denyAll()
                        .requestMatchers(HttpMethod.DELETE, "/api/v1/company-location-materials/**").denyAll()
                        .anyRequest().authenticated())
                .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }
}
