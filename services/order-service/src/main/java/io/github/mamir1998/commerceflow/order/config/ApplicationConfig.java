package io.github.mamir1998.commerceflow.order.config;

import io.github.mamir1998.commerceflow.messaging.MessagingConfiguration;
import io.github.mamir1998.commerceflow.order.adapter.out.catalog.HttpCatalogClient;
import io.github.mamir1998.commerceflow.order.application.CatalogPort;
import io.github.mamir1998.commerceflow.order.application.IdGenerator;
import io.github.mamir1998.commerceflow.order.application.OrderProperties;
import io.github.mamir1998.commerceflow.order.application.saga.SagaProperties;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.info.License;
import io.swagger.v3.oas.models.servers.Server;
import jakarta.validation.constraints.NotNull;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.validation.annotation.Validated;

/** Wiring of ports to adapters and of infrastructure-free collaborators. */
@Configuration(proxyBeanMethods = false)
@Import(MessagingConfiguration.class)
@EnableConfigurationProperties({
  OrderProperties.class,
  SagaProperties.class,
  ApplicationConfig.CatalogClientProperties.class
})
class ApplicationConfig {

  /**
   * @param baseUrl product-service base URL
   * @param connectTimeout TCP connect deadline
   * @param readTimeout deadline for the response once connected
   */
  @Validated
  @ConfigurationProperties("commerceflow.catalog-client")
  record CatalogClientProperties(
      @NotNull URI baseUrl, @NotNull Duration connectTimeout, @NotNull Duration readTimeout) {}

  @Bean
  Clock clock() {
    return Clock.systemUTC();
  }

  @Bean
  IdGenerator idGenerator() {
    return UUID::randomUUID;
  }

  @Bean
  CatalogPort catalogPort(CatalogClientProperties props) {
    return new HttpCatalogClient(props.baseUrl(), props.connectTimeout(), props.readTimeout());
  }

  @Bean
  OpenAPI orderServiceOpenApi() {
    return new OpenAPI()
        .info(
            new Info()
                .title("CommerceFlow order service")
                .version("v1")
                .description(
                    "Checkout API. Requires a bearer JWT; the customer is the token subject."
                        + " POST /orders needs an Idempotency-Key and answers 202 Accepted: the"
                        + " order is durable and progresses asynchronously. Errors are RFC 9457"
                        + " problem details with a stable 'code'.")
                .license(new License().name("MIT")))
        .servers(List.of(new Server().url("/").description("Same origin as this document")));
  }
}
