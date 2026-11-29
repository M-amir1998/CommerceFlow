package io.github.mamir1998.commerceflow.gateway;

import java.nio.charset.StandardCharsets;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Writes RFC 9457 problem responses produced by the gateway itself. The body contains only the
 * status, its standard title and the request id: no exception text, hostnames or stack traces.
 */
final class Problems {

  private Problems() {}

  static Mono<Void> write(ServerWebExchange exchange, HttpStatusCode status) {
    Object requestId = exchange.getAttributes().get(RequestIdFilter.ATTRIBUTE);
    String title =
        status instanceof HttpStatus known ? known.getReasonPhrase() : "Error " + status.value();
    String body =
        "{\"type\":\"about:blank\",\"title\":\""
            + title
            + "\",\"status\":"
            + status.value()
            + (requestId == null ? "" : ",\"requestId\":\"" + requestId + "\"")
            + "}";
    exchange.getResponse().setStatusCode(status);
    exchange.getResponse().getHeaders().setContentType(MediaType.APPLICATION_PROBLEM_JSON);
    DataBuffer buffer =
        exchange.getResponse().bufferFactory().wrap(body.getBytes(StandardCharsets.UTF_8));
    return exchange.getResponse().writeWith(Mono.just(buffer));
  }
}
