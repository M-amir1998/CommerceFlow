package io.github.mamir1998.commerceflow.notification.config;

import static io.github.mamir1998.commerceflow.security.ResourceServerSecurity.PUBLIC_INFRASTRUCTURE;

import io.github.mamir1998.commerceflow.security.ResourceServerSecurity;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Route rules for the notification worker. The bearer-token baseline (JWT validation, Keycloak
 * realm roles, stateless, no CSRF, no Basic or form login) comes from {@link
 * ResourceServerSecurity}.
 *
 * <ul>
 *   <li>The read-only notification view requires {@code operations-admin}.
 *   <li>Health probes and the API description are anonymous; everything else is denied.
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
class SecurityConfig {

  @Bean
  SecurityFilterChain api(HttpSecurity http) throws Exception {
    ResourceServerSecurity.apply(http)
        .authorizeHttpRequests(
            auth ->
                auth.requestMatchers(PUBLIC_INFRASTRUCTURE)
                    .permitAll()
                    .requestMatchers("/api/v1/admin/**")
                    .hasRole(ResourceServerSecurity.OPERATIONS_ADMIN)
                    .anyRequest()
                    .denyAll());
    return http.build();
  }
}
