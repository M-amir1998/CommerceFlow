package io.github.mamir1998.commerceflow.gateway;

import io.github.mamir1998.commerceflow.gateway.RateLimitProperties.Limit;
import io.github.mamir1998.commerceflow.gateway.RedisTokenBucket.Decision;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.Principal;
import java.util.HexFormat;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Distributed rate limiting for routed requests, after authentication (so the token subject is
 * known).
 *
 * <table>
 *   <caption>Policies</caption>
 *   <tr><th>Policy</th><th>Applies to</th><th>Key</th><th>If Redis fails</th></tr>
 *   <tr><td>catalog-read</td><td>catalog route</td><td>client address</td><td>allow</td></tr>
 *   <tr><td>order-read</td><td>GET orders</td><td>token subject</td><td>allow</td></tr>
 *   <tr><td>order-write</td><td>POST orders</td><td>token subject</td><td>reject (503)</td></tr>
 * </table>
 *
 * <p>Order writes fail closed: they are the expensive, abuse-worthy path, and an unlimited burst
 * during a Redis outage would reach the order service, database and saga. Reads fail open, because
 * blocking the catalog while a cache-class dependency is down would turn a partial outage into a
 * full one. Both cases are counted.
 *
 * <p>The client address is the TCP peer. {@code X-Forwarded-For} is not trusted, because any client
 * can set it. Behind a proxy, configure forwarded-header handling explicitly first. Keys hold a
 * SHA-256 prefix of the subject or address, never the raw value.
 */
class RateLimitFilter implements GlobalFilter, Ordered {

  private static final Logger log = LoggerFactory.getLogger(RateLimitFilter.class);
  static final String KEY_PREFIX = "cf:rl:v1:";

  private final RedisTokenBucket bucket;
  private final RateLimitProperties properties;
  private final MeterRegistry meters;

  RateLimitFilter(RedisTokenBucket bucket, RateLimitProperties properties, MeterRegistry meters) {
    this.bucket = bucket;
    this.properties = properties;
    this.meters = meters;
  }

  private record Policy(String name, Limit limit, Mono<String> subject) {}

  @Override
  public int getOrder() {
    // Before routing filters; authentication already ran in the WebFilter chain.
    return 0;
  }

  @Override
  public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
    Policy policy = policyFor(exchange);
    return policy
        .subject()
        .flatMap(subject -> bucket.take(key(policy.name(), subject), policy.limit()))
        .map(Optional::of)
        .timeout(properties.redisTimeout())
        .onErrorResume(
            e -> {
              log.warn(
                  "Rate limiter unavailable for {} ({}); failing {}",
                  policy.name(),
                  e.getClass().getSimpleName(),
                  policy.limit().failOpen() ? "open" : "closed");
              return Mono.just(Optional.empty());
            })
        .defaultIfEmpty(Optional.empty())
        .flatMap(decision -> apply(exchange, chain, policy, decision));
  }

  private Mono<Void> apply(
      ServerWebExchange exchange,
      GatewayFilterChain chain,
      Policy policy,
      Optional<Decision> decision) {
    if (decision.isEmpty()) {
      if (policy.limit().failOpen()) {
        count(policy, "degraded_allowed");
        return chain.filter(exchange);
      }
      count(policy, "degraded_rejected");
      exchange.getResponse().getHeaders().set("Retry-After", "1");
      return Problems.write(exchange, HttpStatus.SERVICE_UNAVAILABLE);
    }
    Decision d = decision.get();
    exchange.getResponse().getHeaders().set("X-RateLimit-Remaining", Long.toString(d.remaining()));
    if (d.allowed()) {
      count(policy, "allowed");
      return chain.filter(exchange);
    }
    count(policy, "limited");
    long seconds = Math.max(1, (d.retryAfterMillis() + 999) / 1000);
    exchange.getResponse().getHeaders().set("Retry-After", Long.toString(seconds));
    return Problems.write(exchange, HttpStatus.TOO_MANY_REQUESTS);
  }

  private Policy policyFor(ServerWebExchange exchange) {
    Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
    boolean orders = route != null && "orders".equals(route.getId());
    if (!orders) {
      // The catalog route, and any route added later without its own policy.
      return new Policy("catalog-read", properties.catalogRead(), Mono.just(address(exchange)));
    }
    Mono<String> subject = exchange.getPrincipal().map(Principal::getName);
    return HttpMethod.POST.equals(exchange.getRequest().getMethod())
        ? new Policy("order-write", properties.orderWrite(), subject)
        : new Policy("order-read", properties.orderRead(), subject);
  }

  private static String address(ServerWebExchange exchange) {
    InetSocketAddress remote = exchange.getRequest().getRemoteAddress();
    return remote == null || remote.getAddress() == null
        ? "unknown"
        : remote.getAddress().getHostAddress();
  }

  static String key(String policy, String subject) {
    try {
      byte[] hash =
          MessageDigest.getInstance("SHA-256").digest(subject.getBytes(StandardCharsets.UTF_8));
      return KEY_PREFIX + policy + ":" + HexFormat.of().formatHex(hash, 0, 16);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private void count(Policy policy, String result) {
    meters
        .counter("gateway.ratelimit.decisions", "policy", policy.name(), "result", result)
        .increment();
  }
}
