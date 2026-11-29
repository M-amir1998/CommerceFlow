package io.github.mamir1998.commerceflow.gateway;

import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.core.annotation.Order;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * Gives every request an {@code X-Request-Id}: a client value is kept only if it has a bounded,
 * log-safe shape (8 to 64 letters, digits, dots, dashes or underscores); otherwise a new UUID
 * replaces it. The id is forwarded upstream and echoed on every response, including requests the
 * security filter rejects (this filter runs before it).
 */
@Component
@Order(-200)
class RequestIdFilter implements WebFilter {

  static final String HEADER = "X-Request-Id";
  static final String ATTRIBUTE = RequestIdFilter.class.getName();
  private static final Pattern SAFE = Pattern.compile("[A-Za-z0-9._-]{8,64}");

  @Override
  public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
    String inbound = exchange.getRequest().getHeaders().getFirst(HEADER);
    String id = inbound != null && SAFE.matcher(inbound).matches() ? inbound : newId();
    ServerHttpRequest request =
        exchange.getRequest().mutate().headers(h -> h.set(HEADER, id)).build();
    ServerWebExchange mutated = exchange.mutate().request(request).build();
    mutated.getAttributes().put(ATTRIBUTE, id);
    mutated
        .getResponse()
        .beforeCommit(
            () -> {
              mutated.getResponse().getHeaders().set(HEADER, id);
              return Mono.empty();
            });
    return chain.filter(mutated);
  }

  private static String newId() {
    return UUID.randomUUID().toString();
  }
}
