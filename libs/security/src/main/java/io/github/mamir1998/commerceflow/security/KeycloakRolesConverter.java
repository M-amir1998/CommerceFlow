package io.github.mamir1998.commerceflow.security;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

/**
 * Maps Keycloak realm roles ({@code realm_access.roles}) to {@code ROLE_*} authorities. Only
 * lower-case role names of the platform's shape are accepted, so Keycloak's built-in roles such as
 * {@code offline_access} or a malformed claim never become authorities. Scopes and client roles are
 * ignored. The principal name is the token subject.
 */
public final class KeycloakRolesConverter implements Converter<Jwt, AbstractAuthenticationToken> {

  private static final Pattern ROLE = Pattern.compile("[a-z][a-z0-9-]{0,63}");

  @Override
  public AbstractAuthenticationToken convert(Jwt jwt) {
    Collection<GrantedAuthority> authorities = new ArrayList<>();
    Object realmAccess = jwt.getClaims().get("realm_access");
    if (realmAccess instanceof Map<?, ?> map && map.get("roles") instanceof List<?> roles) {
      for (Object role : roles) {
        if (role instanceof String name && ROLE.matcher(name).matches()) {
          authorities.add(new SimpleGrantedAuthority("ROLE_" + name));
        }
      }
    }
    return new JwtAuthenticationToken(jwt, authorities, jwt.getSubject());
  }
}
