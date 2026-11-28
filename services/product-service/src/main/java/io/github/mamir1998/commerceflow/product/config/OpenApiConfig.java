package io.github.mamir1998.commerceflow.product.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.info.License;
import io.swagger.v3.oas.models.servers.Server;
import java.util.List;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Metadata for the generated OpenAPI document ({@code /v3/api-docs}). The committed copy in {@code
 * contracts/openapi/product-service.json} is checked against the running service by a contract
 * test, so API changes are always visible in review.
 */
@Configuration(proxyBeanMethods = false)
class OpenApiConfig {

  @Bean
  OpenAPI productServiceOpenApi() {
    return new OpenAPI()
        .info(
            new Info()
                .title("CommerceFlow product service")
                .version("v1")
                .description(
                    "Catalog API. Money is integer minor units plus ISO currency. Errors are"
                        + " RFC 9457 problem details with a stable 'code'. Modifying admin calls"
                        + " require If-Match with the product's ETag.")
                .license(new License().name("MIT")))
        // A fixed, relative server keeps the document independent of host and port, so the
        // committed contract does not change between environments.
        .servers(List.of(new Server().url("/").description("Same origin as this document")));
  }
}
