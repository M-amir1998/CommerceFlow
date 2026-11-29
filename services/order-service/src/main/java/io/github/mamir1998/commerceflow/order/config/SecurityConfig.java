package io.github.mamir1998.commerceflow.order.config;

import static io.github.mamir1998.commerceflow.security.ResourceServerSecurity.CUSTOMER;
import static io.github.mamir1998.commerceflow.security.ResourceServerSecurity.OPERATIONS_ADMIN;
import static io.github.mamir1998.commerceflow.security.ResourceServerSecurity.PUBLIC_INFRASTRUCTURE;

import io.github.mamir1998.commerceflow.security.ResourceServerSecurity;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Route rules for the order API. The bearer-token baseline (JWT validation, Keycloak realm roles,
 * stateless, no CSRF, no Basic or form login) comes from {@link ResourceServerSecurity}.
 *
 * <ul>
 *   <li>The customer is the token's {@code sub}. No header or body field can name another customer.
 *   <li>{@code customer} may place and read own orders; {@code operations-admin} may read any order
 *       and use the saga admin API.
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
                    .requestMatchers(HttpMethod.POST, "/api/v1/orders")
                    .hasRole(CUSTOMER)
                    .requestMatchers(HttpMethod.GET, "/api/v1/orders")
                    .hasRole(CUSTOMER)
                    .requestMatchers(HttpMethod.GET, "/api/v1/orders/*")
                    .hasAnyRole(CUSTOMER, OPERATIONS_ADMIN)
                    .requestMatchers("/api/v1/admin/**")
                    .hasRole(OPERATIONS_ADMIN)
                    .anyRequest()
                    .denyAll());
    return http.build();
  }
}
