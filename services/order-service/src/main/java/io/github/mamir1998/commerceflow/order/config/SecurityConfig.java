package io.github.mamir1998.commerceflow.order.config;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.converter.Converter;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Resource-server security for the order API.
 *
 * <ul>
 *   <li>Every order route requires a valid JWT: signature, issuer, expiry and audience are checked
 *       by Spring Security against the configured issuer (Keycloak, milestone 9). The issuer's keys
 *       are fetched lazily, so the service starts even if the identity provider is down.
 *   <li>The customer is the token's {@code sub}. No header or body field can name another customer.
 *   <li>Roles come from Keycloak's {@code realm_access.roles} claim: {@code customer} may place and
 *       read own orders; {@code operations-admin} may read any order and use the saga admin API.
 *   <li>Stateless bearer-token API without cookies, so there is no session and CSRF protection is
 *       not applicable (it protects cookie-authenticated browsers).
 *   <li>Only health probes are anonymous; everything not listed is denied.
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
class SecurityConfig {

  static final String CUSTOMER = "customer";
  static final String OPERATIONS_ADMIN = "operations-admin";

  @Bean
  SecurityFilterChain api(HttpSecurity http) throws Exception {
    http.authorizeHttpRequests(
            auth ->
                auth.requestMatchers("/actuator/health/**", "/actuator/health")
                    .permitAll()
                    .requestMatchers("/v3/api-docs", "/v3/api-docs/**")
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
                    .denyAll())
        .oauth2ResourceServer(
            oauth -> oauth.jwt(jwt -> jwt.jwtAuthenticationConverter(new KeycloakRolesConverter())))
        .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .csrf(csrf -> csrf.disable())
        .httpBasic(basic -> basic.disable())
        .formLogin(form -> form.disable())
        .cors(Customizer.withDefaults());
    return http.build();
  }

  /** Maps Keycloak realm roles ({@code realm_access.roles}) to {@code ROLE_*} authorities. */
  static final class KeycloakRolesConverter implements Converter<Jwt, AbstractAuthenticationToken> {

    @Override
    public AbstractAuthenticationToken convert(Jwt jwt) {
      Collection<GrantedAuthority> authorities = new ArrayList<>();
      Object realmAccess = jwt.getClaims().get("realm_access");
      if (realmAccess instanceof Map<?, ?> map && map.get("roles") instanceof List<?> roles) {
        for (Object role : roles) {
          if (role instanceof String name && name.matches("[a-z][a-z0-9-]{0,63}")) {
            authorities.add(new SimpleGrantedAuthority("ROLE_" + name));
          }
        }
      }
      return new JwtAuthenticationToken(jwt, authorities, jwt.getSubject());
    }
  }
}
