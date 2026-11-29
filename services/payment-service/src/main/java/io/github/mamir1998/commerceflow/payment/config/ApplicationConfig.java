package io.github.mamir1998.commerceflow.payment.config;

import io.github.mamir1998.commerceflow.messaging.MessagingConfiguration;
import io.github.mamir1998.commerceflow.payment.application.PaymentProperties;
import java.time.Clock;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/** Wiring for infrastructure-free collaborators. */
@Configuration(proxyBeanMethods = false)
@Import(MessagingConfiguration.class)
@EnableConfigurationProperties(PaymentProperties.class)
class ApplicationConfig {

  @Bean
  Clock clock() {
    return Clock.systemUTC();
  }
}
