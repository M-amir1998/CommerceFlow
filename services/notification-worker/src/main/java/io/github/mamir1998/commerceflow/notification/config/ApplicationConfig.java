package io.github.mamir1998.commerceflow.notification.config;

import io.github.mamir1998.commerceflow.messaging.MessagingConfiguration;
import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/** Wiring for infrastructure-free collaborators. */
@Configuration(proxyBeanMethods = false)
@Import(MessagingConfiguration.class)
class ApplicationConfig {

  @Bean
  Clock clock() {
    return Clock.systemUTC();
  }
}
