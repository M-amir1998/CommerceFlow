package io.github.mamir1998.commerceflow.notification.config;

import java.util.Map;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;

/**
 * Fails startup with a clear message when a mandatory setting is missing.
 *
 * <p>Without this check, Spring Boot's property binder passes an unresolved placeholder such as
 * {@code ${NOTIFICATIONS_DB_PASSWORD}} through as literal text. The service then fails later with a
 * misleading "password authentication failed" error from PostgreSQL. This check runs after all
 * configuration sources are loaded and before any bean is created.
 *
 * <p>Registered in {@code META-INF/spring.factories}.
 */
public class RequiredSettingsCheck implements EnvironmentPostProcessor, Ordered {

  /** Spring property to the environment variable an operator should set. */
  static final Map<String, String> REQUIRED =
      Map.of("spring.datasource.password", "NOTIFICATIONS_DB_PASSWORD");

  @Override
  public void postProcessEnvironment(
      ConfigurableEnvironment environment, SpringApplication application) {
    REQUIRED.forEach(
        (property, variable) -> {
          String value;
          try {
            value = environment.getProperty(property);
          } catch (IllegalArgumentException unresolvablePlaceholder) {
            value = null;
          }
          if (value == null || value.isBlank() || value.contains("${")) {
            throw new IllegalStateException(
                "Missing required setting "
                    + variable
                    + " ("
                    + property
                    + "). Set it in the environment; see .env.example and scripts/init-env.*");
          }
        });
  }

  /** Run after config data (application.yaml, profiles) has been loaded. */
  @Override
  public int getOrder() {
    return Ordered.LOWEST_PRECEDENCE;
  }
}
