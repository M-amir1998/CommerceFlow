package io.github.mamir1998.commerceflow.order.adapter.in.web;

import io.github.mamir1998.commerceflow.order.application.CatalogPort;
import io.github.mamir1998.commerceflow.order.application.OrderExceptions.IdempotencyConflictException;
import io.github.mamir1998.commerceflow.order.application.OrderExceptions.InvalidCursorException;
import io.github.mamir1998.commerceflow.order.application.OrderExceptions.InvalidPageSizeException;
import io.github.mamir1998.commerceflow.order.application.OrderExceptions.OrderNotFoundException;
import io.github.mamir1998.commerceflow.order.application.OrderExceptions.ProductsUnavailableException;
import io.github.mamir1998.commerceflow.order.domain.DomainValidationException;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * Maps exceptions to RFC 9457 problem responses with a stable {@code code}. Bodies never contain
 * stack traces, SQL or exception class names.
 */
@RestControllerAdvice
class ApiExceptionHandler extends ResponseEntityExceptionHandler {

  private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);
  private static final String TYPE_PREFIX = "urn:commerceflow:problem:";

  @ExceptionHandler(DomainValidationException.class)
  ProblemDetail handleDomainValidation(DomainValidationException e) {
    return problem(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", e.getMessage());
  }

  @ExceptionHandler(OrderController.MissingIdempotencyKeyException.class)
  ProblemDetail handleMissingKey(OrderController.MissingIdempotencyKeyException e) {
    return problem(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED", e.getMessage());
  }

  @ExceptionHandler(IdempotencyConflictException.class)
  ProblemDetail handleIdempotencyConflict(IdempotencyConflictException e) {
    return problem(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED", e.getMessage());
  }

  @ExceptionHandler(ProductsUnavailableException.class)
  ProblemDetail handleUnavailable(ProductsUnavailableException e) {
    ProblemDetail pd =
        problem(HttpStatus.UNPROCESSABLE_CONTENT, "PRODUCTS_UNAVAILABLE", e.getMessage());
    pd.setProperty("skus", e.skus());
    return pd;
  }

  @ExceptionHandler(CatalogPort.CatalogUnavailableException.class)
  ResponseEntity<ProblemDetail> handleCatalogDown(CatalogPort.CatalogUnavailableException e) {
    log.warn("Catalog unavailable", e);
    return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
        .header(HttpHeaders.RETRY_AFTER, Long.toString(e.retryAfterSeconds()))
        .body(
            problem(
                HttpStatus.SERVICE_UNAVAILABLE,
                "CATALOG_UNAVAILABLE",
                "Prices could not be checked right now; retry with the same Idempotency-Key"));
  }

  @ExceptionHandler(OrderNotFoundException.class)
  ProblemDetail handleNotFound(OrderNotFoundException e) {
    return problem(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", e.getMessage());
  }

  @ExceptionHandler({InvalidCursorException.class, InvalidPageSizeException.class})
  ProblemDetail handleQuery(RuntimeException e) {
    return problem(HttpStatus.BAD_REQUEST, "INVALID_QUERY", e.getMessage());
  }

  @ExceptionHandler(org.springframework.security.access.AccessDeniedException.class)
  ProblemDetail handleDenied(org.springframework.security.access.AccessDeniedException e) {
    return problem(HttpStatus.FORBIDDEN, "FORBIDDEN", "Not allowed");
  }

  @ExceptionHandler(Exception.class)
  ProblemDetail handleUnexpected(Exception e) {
    log.error("Unhandled exception while processing request", e);
    return problem(
        HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "An unexpected error occurred");
  }

  @Override
  protected ResponseEntity<Object> handleMethodArgumentNotValid(
      MethodArgumentNotValidException ex,
      HttpHeaders headers,
      HttpStatusCode status,
      WebRequest request) {
    List<Map<String, String>> errors =
        ex.getBindingResult().getFieldErrors().stream()
            .map(
                fe ->
                    Map.of(
                        "field",
                        fe.getField(),
                        "message",
                        fe.getDefaultMessage() == null ? "is invalid" : fe.getDefaultMessage()))
            .toList();
    ProblemDetail body =
        problem(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Request body is invalid");
    body.setProperty("errors", errors);
    return ResponseEntity.badRequest().body(body);
  }

  /** Framework errors: add a code and never echo parser details (which can quote the input). */
  @Override
  protected ResponseEntity<Object> createResponseEntity(
      Object body, HttpHeaders headers, HttpStatusCode statusCode, WebRequest request) {
    if (body instanceof ProblemDetail pd && !hasCode(pd)) {
      HttpStatus status = HttpStatus.resolve(statusCode.value());
      String code = status == null ? "HTTP_" + statusCode.value() : status.name();
      String detail =
          statusCode.value() == 400
              ? "Request could not be read or has invalid parameters"
              : pd.getDetail();
      return new ResponseEntity<>(problem(statusCode, code, detail), headers, statusCode);
    }
    return super.createResponseEntity(body, headers, statusCode, request);
  }

  private static boolean hasCode(ProblemDetail pd) {
    Map<String, Object> properties = pd.getProperties();
    return properties != null && properties.containsKey("code");
  }

  static ProblemDetail problem(HttpStatusCode status, String code, String detail) {
    ProblemDetail pd = ProblemDetail.forStatusAndDetail(status, detail);
    pd.setType(URI.create(TYPE_PREFIX + code.toLowerCase(Locale.ROOT).replace('_', '-')));
    HttpStatus resolved = HttpStatus.resolve(status.value());
    pd.setTitle(resolved == null ? "Error" : resolved.getReasonPhrase());
    pd.setProperty("code", code);
    return pd;
  }
}
