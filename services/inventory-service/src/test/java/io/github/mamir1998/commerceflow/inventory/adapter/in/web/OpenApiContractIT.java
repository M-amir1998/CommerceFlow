package io.github.mamir1998.commerceflow.inventory.adapter.in.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.mamir1998.commerceflow.inventory.support.PostgresIntegrationTest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Contract test: the OpenAPI document generated from the running code must equal the committed
 * {@code contracts/openapi/inventory-service.json}. Any API change therefore shows up as a diff in
 * review. After an intentional change, regenerate the file with:
 *
 * <pre>./mvnw -Pintegration -pl services/inventory-service verify -Dopenapi.update=true</pre>
 */
@AutoConfigureMockMvc
class OpenApiContractIT extends PostgresIntegrationTest {

  private static final Path CONTRACT =
      Path.of("..", "..", "contracts", "openapi", "inventory-service.json");
  private static final JsonMapper JSON =
      JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT).build();

  @Autowired private MockMvc mvc;

  @Test
  void generatedDocumentMatchesCommittedContract() throws Exception {
    String generated =
        mvc.perform(get("/v3/api-docs"))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString(StandardCharsets.UTF_8);
    JsonNode actual = JSON.readTree(generated);

    if (Boolean.getBoolean("openapi.update") || !Files.exists(CONTRACT)) {
      Files.createDirectories(CONTRACT.getParent());
      // Normalize to LF so the committed file is identical on Windows and Linux.
      String pretty = JSON.writeValueAsString(actual).replace("\r\n", "\n") + "\n";
      Files.writeString(CONTRACT, pretty, StandardCharsets.UTF_8);
      assertThat(Boolean.getBoolean("openapi.update"))
          .as(
              "Contract file was missing and has been generated at %s; review and commit it",
              CONTRACT)
          .isTrue();
    }

    JsonNode committed = JSON.readTree(Files.readString(CONTRACT, StandardCharsets.UTF_8));
    assertThat(actual)
        .as("API changed. Review, then regenerate with -Dopenapi.update=true")
        .isEqualTo(committed);
  }
}
