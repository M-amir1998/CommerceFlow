package io.github.mamir1998.commerceflow.gateway;

import java.net.ConnectException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebExceptionHandler;
import reactor.core.publisher.Mono;

/**
 * Maps failures to RFC 9457 problem responses without internals: an upstream timeout is 504, an
 * unreachable upstream is 503, any other upstream I/O failure is 502, and a status the framework
 * already chose (for example 404 for no route) is kept. The body carries the request id so a client
 * report can be matched to the logs.
 */
@Component
@Order(-2)
class UpstreamErrorHandler implements WebExceptionHandler {

  private static final Logger log = LoggerFactory.getLogger(UpstreamErrorHandler.class);

  @Override
  public Mono<Void> handle(ServerWebExchange exchange, Throwable error) {
    if (exchange.getResponse().isCommitted()) {
      return Mono.error(error);
    }
    HttpStatusCode status = statusFor(error);
    Object requestId = exchange.getAttributes().get(RequestIdFilter.ATTRIBUTE);
    if (status.is5xxServerError()) {
      log.warn(
          "Upstream failure for {} {} (request id {}): {}",
          exchange.getRequest().getMethod(),
          exchange.getRequest().getPath(),
          requestId,
          error.getClass().getSimpleName());
    }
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

  static HttpStatusCode statusFor(Throwable error) {
    for (Throwable t = error; t != null; t = t.getCause()) {
      if (t instanceof TimeoutException) {
        return HttpStatus.GATEWAY_TIMEOUT;
      }
      if (t instanceof ConnectException || t instanceof UnknownHostException) {
        return HttpStatus.SERVICE_UNAVAILABLE;
      }
    }
    if (error instanceof ResponseStatusException rse) {
      return rse.getStatusCode();
    }
    return HttpStatus.BAD_GATEWAY;
  }
}
