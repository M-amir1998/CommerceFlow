package io.github.mamir1998.commerceflow.gateway;

import io.netty.resolver.DefaultAddressResolverGroup;
import java.time.Duration;
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.reactive.JwkSetUriReactiveJwtDecoderBuilderCustomizer;
import org.springframework.cloud.gateway.config.HttpClientCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.http.client.HttpClient;

/**
 * Name resolution for the gateway's outgoing connections (upstream services and the JWKS endpoint):
 * use the JVM resolver, which caches for 30 seconds, instead of Reactor Netty's own DNS resolver.
 *
 * <p>Why: Reactor Netty caches answers for the TTL the DNS server sends. Docker's embedded DNS
 * sends up to 600 s, so after a container was recreated with a new IP (Keycloak or a service), the
 * gateway kept connecting to the old address for up to ten minutes, while the servlet services,
 * which use the JVM resolver, recovered within 30 s. This was found in the Compose stack: Keycloak
 * was recreated, and order placement through the gateway answered 503 until the gateway restarted.
 */
@Configuration(proxyBeanMethods = false)
class DnsConfig {

  static HttpClient withJvmResolver(HttpClient client) {
    return client.resolver(DefaultAddressResolverGroup.INSTANCE);
  }

  /** Upstream routes. */
  @Bean
  HttpClientCustomizer jvmResolverForUpstreams() {
    return DnsConfig::withJvmResolver;
  }

  /**
   * JWKS fetches, when keys come from {@code jwk-set-uri}. Rotated or re-imported keys are fetched
   * again for an unknown key id, which needs a resolvable, current address.
   */
  @Bean
  JwkSetUriReactiveJwtDecoderBuilderCustomizer jvmResolverForJwks() {
    WebClient client =
        WebClient.builder()
            .clientConnector(
                new ReactorClientHttpConnector(
                    withJvmResolver(HttpClient.create()).responseTimeout(Duration.ofSeconds(5))))
            .build();
    return builder -> builder.webClient(client);
  }
}
