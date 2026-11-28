package io.github.mamir1998.commerceflow.product.adapter.in.web;

import io.github.mamir1998.commerceflow.product.application.CatalogException;
import io.github.mamir1998.commerceflow.product.application.DuplicateSkuException;
import io.github.mamir1998.commerceflow.product.application.InvalidQueryException;
import io.github.mamir1998.commerceflow.product.application.ProductNotFoundException;
import io.github.mamir1998.commerceflow.product.application.StaleVersionException;
import io.github.mamir1998.commerceflow.product.application.UnsupportedCurrencyException;
import io.github.mamir1998.commerceflow.product.domain.DomainValidationException;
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
 * Maps exceptions to RFC 9457 problem responses ({@code application/problem+json}). Every problem
 * carries a stable {@code code} property. Error bodies never contain stack traces, SQL or exception
 * class names; unexpected errors are logged server-side and answered with a generic 500.
 */
@RestControllerAdvice
class ApiExceptionHandler extends ResponseEntityExceptionHandler {

  private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);
  private static final String TYPE_PREFIX = "urn:commerceflow:problem:";

  @ExceptionHandler(CatalogException.class)
  ProblemDetail handleCatalog(CatalogException e) {
    HttpStatus status =
        switch (e) {
          case ProductNotFoundException ignored -> HttpStatus.NOT_FOUND;
          case DuplicateSkuException ignored -> HttpStatus.CONFLICT;
          case StaleVersionException ignored -> HttpStatus.PRECONDITION_FAILED;
          case UnsupportedCurrencyException ignored -> HttpStatus.BAD_REQUEST;
          case InvalidQueryException ignored -> HttpStatus.BAD_REQUEST;
          default -> HttpStatus.BAD_REQUEST;
        };
    return problem(status, e.code(), e.getMessage());
  }

  @ExceptionHandler(DomainValidationException.class)
  ProblemDetail handleDomainValidation(DomainValidationException e) {
    return problem(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", e.getMessage());
  }

  @ExceptionHandler(ETags.PreconditionRequiredException.class)
  ProblemDetail handleMissingIfMatch(ETags.PreconditionRequiredException e) {
    return problem(HttpStatus.PRECONDITION_REQUIRED, "PRECONDITION_REQUIRED", e.getMessage());
  }

  @ExceptionHandler(ETags.InvalidIfMatchException.class)
  ProblemDetail handleInvalidIfMatch(ETags.InvalidIfMatchException e) {
    return problem(HttpStatus.BAD_REQUEST, "INVALID_IF_MATCH", e.getMessage());
  }

  /** Last resort. The client learns nothing about internals; the log keeps the details. */
  @ExceptionHandler(Exception.class)
  ProblemDetail handleUnexpected(Exception e) {
    log.error("Unhandled exception while processing request", e);
    return problem(
        HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "An unexpected error occurred");
  }

  /** Bean Validation failures: list each invalid field, without echoing the rejected value. */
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

  /**
   * Framework-raised errors (malformed JSON, unknown properties, wrong parameter types, 404 for
   * unmapped paths, 405, 415). Spring already builds a ProblemDetail; we add a code and make sure
   * no parser detail (which can quote the request) reaches the client.
   */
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

  private static ProblemDetail problem(HttpStatusCode status, String code, String detail) {
    ProblemDetail pd = ProblemDetail.forStatusAndDetail(status, detail);
    pd.setType(URI.create(TYPE_PREFIX + code.toLowerCase(Locale.ROOT).replace('_', '-')));
    HttpStatus resolved = HttpStatus.resolve(status.value());
    pd.setTitle(resolved == null ? "Error" : resolved.getReasonPhrase());
    pd.setProperty("code", code);
    return pd;
  }
}
