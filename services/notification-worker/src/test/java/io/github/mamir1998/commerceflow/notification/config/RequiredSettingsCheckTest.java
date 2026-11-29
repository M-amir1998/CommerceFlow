package io.github.mamir1998.commerceflow.notification.config;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

class RequiredSettingsCheckTest {

  private static StandardEnvironment environmentWith(Map<String, Object> values) {
    StandardEnvironment env = new StandardEnvironment();
    env.getPropertySources().addFirst(new MapPropertySource("test", values));
    return env;
  }

  private static void check(StandardEnvironment env) {
    new RequiredSettingsCheck().postProcessEnvironment(env, new SpringApplication());
  }

  @Test
  void unresolvedPlaceholderFailsWithTheVariableName() {
    StandardEnvironment env =
        environmentWith(
            Map.of("spring.datasource.password", "${NOTIFICATIONS_DB_PASSWORD_THAT_IS_NOT_SET}"));

    assertThatThrownBy(() -> check(env))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("NOTIFICATIONS_DB_PASSWORD");
  }

  @Test
  void missingOrBlankValueFails() {
    assertThatThrownBy(() -> check(environmentWith(Map.of())))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> check(environmentWith(Map.of("spring.datasource.password", " "))))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void presentValuePasses() {
    assertThatCode(
            () -> check(environmentWith(Map.of("spring.datasource.password", "local-secret"))))
        .doesNotThrowAnyException();
  }
}
