package io.github.mamir1998.commerceflow.security;

import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;

/**
 * Common resource-server settings for every CommerceFlow HTTP service.
 *
 * <ul>
 *   <li>Bearer JWTs only: signature, issuer, expiry and audience are validated by Spring Security
 *       against the configured issuer ({@code spring.security.oauth2.resourceserver.jwt.*}). The
 *       issuer's keys are fetched lazily, so a service starts while the identity provider is down.
 *   <li>Stateless: no session and no cookies, so CSRF protection does not apply (it protects
 *       cookie-authenticated browsers). HTTP Basic and form login are disabled.
 * </ul>
 *
 * Route rules stay in each service, ending in {@code denyAll()} for anything not listed.
 */
public final class ResourceServerSecurity {

  /** Realm roles used across the platform (see deployment/keycloak/realm-commerceflow.json). */
  public static final String CUSTOMER = "customer";

  public static final String CATALOG_ADMIN = "catalog-admin";
  public static final String INVENTORY_ADMIN = "inventory-admin";
  public static final String OPERATIONS_ADMIN = "operations-admin";
  public static final String INTERNAL_SERVICE = "internal-service";

  /**
   * Anonymous endpoints: liveness and readiness probes, the Prometheus scrape and the API
   * description. Service ports are internal (cluster network or loopback) and never routed by the
   * gateway; metrics carry bounded labels only, no order, customer or token data.
   */
  public static final String[] PUBLIC_INFRASTRUCTURE = {
    "/actuator/health",
    "/actuator/health/**",
    "/actuator/prometheus",
    "/v3/api-docs",
    "/v3/api-docs/**"
  };

  private ResourceServerSecurity() {}

  public static HttpSecurity apply(HttpSecurity http) throws Exception {
    return http.oauth2ResourceServer(
            oauth -> oauth.jwt(jwt -> jwt.jwtAuthenticationConverter(new KeycloakRolesConverter())))
        .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .csrf(csrf -> csrf.disable())
        .httpBasic(basic -> basic.disable())
        .formLogin(form -> form.disable())
        .logout(logout -> logout.disable())
        .requestCache(cache -> cache.disable());
  }
}
