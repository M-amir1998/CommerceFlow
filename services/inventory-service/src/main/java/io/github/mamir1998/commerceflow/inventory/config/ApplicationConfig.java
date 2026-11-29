package io.github.mamir1998.commerceflow.inventory.config;

import io.github.mamir1998.commerceflow.inventory.application.IdGenerator;
import io.github.mamir1998.commerceflow.inventory.application.InventoryProperties;
import io.github.mamir1998.commerceflow.messaging.MessagingConfiguration;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.info.License;
import io.swagger.v3.oas.models.servers.Server;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/**
 * Wiring for infrastructure-free collaborators. Tests replace the clock with a controllable one.
 */
@Configuration(proxyBeanMethods = false)
@Import(MessagingConfiguration.class)
@EnableConfigurationProperties(InventoryProperties.class)
class ApplicationConfig {

  @Bean
  Clock clock() {
    return Clock.systemUTC();
  }

  @Bean
  IdGenerator idGenerator() {
    return UUID::randomUUID;
  }

  @Bean
  OpenAPI inventoryServiceOpenApi() {
    return new OpenAPI()
        .info(
            new Info()
                .title("CommerceFlow inventory service")
                .version("v1")
                .description(
                    "Stock levels and reservations. /internal routes are service-to-service"
                        + " commands (the order saga will send them over Kafka); /api/v1/admin"
                        + " routes are for inventory administrators. Errors are RFC 9457 problem"
                        + " details with a stable 'code'.")
                .license(new License().name("MIT")))
        .servers(List.of(new Server().url("/").description("Same origin as this document")));
  }
}
