package io.github.mamir1998.commerceflow.inventory.adapter.in.web;

import io.github.mamir1998.commerceflow.inventory.application.InventoryExceptions.InvalidDeadlineException;
import io.github.mamir1998.commerceflow.inventory.application.InventoryExceptions.StockAdjustmentRejectedException;
import io.github.mamir1998.commerceflow.inventory.application.InventoryExceptions.StockItemNotFoundException;
import io.github.mamir1998.commerceflow.inventory.domain.DomainValidationException;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.PessimisticLockingFailureException;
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

  @ExceptionHandler(InvalidDeadlineException.class)
  ProblemDetail handleDeadline(InvalidDeadlineException e) {
    return problem(HttpStatus.BAD_REQUEST, "INVALID_DEADLINE", e.getMessage());
  }

  @ExceptionHandler(StockItemNotFoundException.class)
  ProblemDetail handleStockNotFound(StockItemNotFoundException e) {
    return problem(HttpStatus.NOT_FOUND, "STOCK_ITEM_NOT_FOUND", e.getMessage());
  }

  @ExceptionHandler(StockAdjustmentRejectedException.class)
  ProblemDetail handleAdjustment(StockAdjustmentRejectedException e) {
    return problem(HttpStatus.CONFLICT, "STOCK_ADJUSTMENT_REJECTED", e.getMessage());
  }

  /** Lock conflict that persisted through all retries: temporary, the client may retry. */
  @ExceptionHandler(PessimisticLockingFailureException.class)
  ProblemDetail handleContention(PessimisticLockingFailureException e) {
    log.warn("Lock contention persisted after retries", e);
    return problem(
        HttpStatus.SERVICE_UNAVAILABLE, "CONTENTION", "Stock is contended; retry the same request");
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
