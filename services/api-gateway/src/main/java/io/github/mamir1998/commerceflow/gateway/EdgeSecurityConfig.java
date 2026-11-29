package io.github.mamir1998.commerceflow.gateway;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.context.NoOpServerSecurityContextRepository;
import org.springframework.security.web.server.savedrequest.NoOpServerRequestCache;

/**
 * Edge checks. The gateway rejects what it can early: anything outside the route allowlist, and
 * order requests without a valid token (signature, issuer, audience, expiry). It does not decide
 * roles or ownership: the services do that, and they validate the token again, so a request that
 * bypasses the gateway gains nothing (ADR 0009).
 */
@Configuration(proxyBeanMethods = false)
@EnableWebFluxSecurity
class EdgeSecurityConfig {

  @Bean
  SecurityWebFilterChain edge(ServerHttpSecurity http) {
    return http.authorizeExchange(
            ex ->
                // Probes; the actuator itself (metrics included) only exists on the management
                // port, which is never published, so /actuator/** on the public port is a 404.
                ex.pathMatchers(
                        "/readyz",
                        "/livez",
                        "/actuator/health",
                        "/actuator/health/**",
                        "/actuator/prometheus")
                    .permitAll()
                    .pathMatchers(HttpMethod.GET, "/api/v1/products", "/api/v1/products/**")
                    .permitAll()
                    .pathMatchers(HttpMethod.HEAD, "/api/v1/products", "/api/v1/products/**")
                    .permitAll()
                    .pathMatchers(HttpMethod.GET, "/api/v1/orders", "/api/v1/orders/*")
                    .authenticated()
                    .pathMatchers(HttpMethod.POST, "/api/v1/orders")
                    .authenticated()
                    .anyExchange()
                    .denyAll())
        .oauth2ResourceServer(oauth -> oauth.jwt(jwt -> {}))
        .securityContextRepository(NoOpServerSecurityContextRepository.getInstance())
        .requestCache(cache -> cache.requestCache(NoOpServerRequestCache.getInstance()))
        .csrf(ServerHttpSecurity.CsrfSpec::disable)
        .httpBasic(ServerHttpSecurity.HttpBasicSpec::disable)
        .formLogin(ServerHttpSecurity.FormLoginSpec::disable)
        .logout(ServerHttpSecurity.LogoutSpec::disable)
        .build();
  }
}
