package io.github.mamir1998.commerceflow.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;

class KeycloakRolesConverterTest {

  private final KeycloakRolesConverter converter = new KeycloakRolesConverter();

  private static Jwt token(Map<String, Object> claims) {
    Jwt.Builder b =
        Jwt.withTokenValue("t")
            .header("alg", "RS256")
            .subject("user-1")
            .issuedAt(Instant.parse("2026-01-01T00:00:00Z"))
            .expiresAt(Instant.parse("2026-01-01T00:05:00Z"));
    claims.forEach(b::claim);
    return b.build();
  }

  private List<String> authorities(Map<String, Object> claims) {
    return converter.convert(token(claims)).getAuthorities().stream()
        .map(GrantedAuthority::getAuthority)
        .toList();
  }

  @Test
  void realmRolesBecomeRoleAuthoritiesAndSubjectIsThePrincipal() {
    Jwt jwt =
        token(Map.of("realm_access", Map.of("roles", List.of("customer", "operations-admin"))));

    var auth = converter.convert(jwt);

    assertThat(auth.getName()).isEqualTo("user-1");
    assertThat(auth.getAuthorities())
        .extracting(GrantedAuthority::getAuthority)
        .containsExactlyInAnyOrder("ROLE_customer", "ROLE_operations-admin");
  }

  @Test
  void builtInMalformedAndNonStringRolesAreIgnored() {
    assertThat(
            authorities(
                Map.of(
                    "realm_access",
                    Map.of(
                        "roles",
                        List.of(
                            "offline_access",
                            "uma_authorization",
                            "Admin",
                            "ROLE_x",
                            "",
                            42,
                            "default-roles-commerceflow",
                            "customer")))))
        .containsExactlyInAnyOrder("ROLE_customer", "ROLE_default-roles-commerceflow");
  }

  @Test
  void missingOrWronglyShapedClaimsGiveNoAuthorities() {
    assertThat(authorities(Map.of())).isEmpty();
    assertThat(authorities(Map.of("realm_access", "customer"))).isEmpty();
    assertThat(authorities(Map.of("realm_access", Map.of("roles", "customer")))).isEmpty();
    assertThat(authorities(Map.of("roles", List.of("customer")))).as("top-level roles").isEmpty();
    assertThat(authorities(Map.of("scope", "customer"))).as("scopes are not roles").isEmpty();
  }
}
