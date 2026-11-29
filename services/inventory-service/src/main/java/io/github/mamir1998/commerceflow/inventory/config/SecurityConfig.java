package io.github.mamir1998.commerceflow.inventory.config;

import static io.github.mamir1998.commerceflow.security.ResourceServerSecurity.PUBLIC_INFRASTRUCTURE;

import io.github.mamir1998.commerceflow.security.ResourceServerSecurity;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Route rules for the inventory service. The bearer-token baseline (JWT validation, Keycloak realm
 * roles, stateless, no CSRF, no Basic or form login) comes from {@link ResourceServerSecurity}.
 *
 * <ul>
 *   <li>Stock administration requires {@code inventory-admin}.
 *   <li>The internal reservation API requires the {@code internal-service} identity. It is never
 *       routed by the gateway; the saga uses Kafka commands, not this API.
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
                    .hasRole(ResourceServerSecurity.INVENTORY_ADMIN)
                    .requestMatchers("/internal/**")
                    .hasRole(ResourceServerSecurity.INTERNAL_SERVICE)
                    .anyRequest()
                    .denyAll());
    return http.build();
  }
}
