package io.github.mamir1998.commerceflow.product.config;

import static io.github.mamir1998.commerceflow.security.ResourceServerSecurity.PUBLIC_INFRASTRUCTURE;

import io.github.mamir1998.commerceflow.security.ResourceServerSecurity;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Route rules for the catalog API. The bearer-token baseline (JWT validation, Keycloak realm roles,
 * stateless, no CSRF, no Basic or form login) comes from {@link ResourceServerSecurity}.
 *
 * <ul>
 *   <li>Browsing the catalog ({@code GET /api/v1/products/**}) is public: prices and names are not
 *       secret, and the order service reads them without a user token.
 *   <li>Product administration requires {@code catalog-admin}.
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
                    .requestMatchers(HttpMethod.GET, "/api/v1/products", "/api/v1/products/**")
                    .permitAll()
                    .requestMatchers("/api/v1/admin/**")
                    .hasRole(ResourceServerSecurity.CATALOG_ADMIN)
                    .anyRequest()
                    .denyAll());
    return http.build();
  }
}
