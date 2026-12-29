package app.mani.api.config;

import app.mani.api.McpAuth;
import com.nimbusds.jose.jwk.source.ImmutableSecret;
import java.nio.charset.StandardCharsets;
import java.util.List;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

/** Stateless login: clients send "Authorization: Bearer <token>" on every call. Only health, register and login are open. */
@Configuration
@EnableWebSecurity
public class SecurityConfig {

  /** The MCP server and the sign-in steps for it. It takes only its own passes, never the web app's token. */
  @Bean
  @Order(1)
  SecurityFilterChain mcpChain(HttpSecurity http, McpAuth auth) throws Exception {
    String challenge = "Bearer resource_metadata=\"" + auth.metadataUrl() + "\"";
    http.securityMatcher("/mcp", "/oauth/**", "/.well-known/**")
        .csrf(c -> c.disable())
        .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .authorizeHttpRequests(a -> a.requestMatchers("/mcp").authenticated().anyRequest().permitAll())
        .oauth2ResourceServer(o -> o.protectedResourceMetadata(m -> m.protectedResourceMetadataCustomizer(auth::describe)).jwt(j -> j.decoder(auth.accessDecoder())).authenticationEntryPoint((req, res, e) -> {
          res.setHeader("WWW-Authenticate", challenge + (req.getHeader("Authorization") == null ? "" : ", error=\"invalid_token\""));
          res.setStatus(401);
        }));
    return http.build();
  }

  @Bean
  SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
    http.cors(Customizer.withDefaults())
        .csrf(c -> c.disable()) // data calls use a bearer token, never cookies, so there is nothing for CSRF to ride on
        .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .authorizeHttpRequests(a -> a
            .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
            .requestMatchers("/api/health", "/api/auth/register", "/api/auth/login", "/api/auth/forgot", "/api/auth/reset", "/api/auth/google", "/api/auth/google/done").permitAll()
            .anyRequest().authenticated())
        .oauth2ResourceServer(o -> o.jwt(Customizer.withDefaults()));
    return http.build();
  }

  @Bean
  SecretKey jwtKey(@Value("${mani.jwt-secret:}") String secret) {
    byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
    if (bytes.length < 32) {
      throw new IllegalStateException("Set MANI_JWT_SECRET to a random string of at least 32 characters (for example in .env.local). It signs the login tokens.");
    }
    return new SecretKeySpec(bytes, "HmacSHA256");
  }

  @Bean
  JwtEncoder jwtEncoder(SecretKey key) { return new NimbusJwtEncoder(new ImmutableSecret<>(key)); }

  @Bean
  JwtDecoder jwtDecoder(SecretKey key, JdbcTemplate jdbc) {
    NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(key).macAlgorithm(MacAlgorithm.HS256).build();
    // A signed, unexpired token is not enough: the account must still exist, or a deleted user's open app keeps saving data.
    // Login tokens have no audience. Anything that names one (a pass for the MCP server, for example) is not a login.
    OAuth2TokenValidator<Jwt> notForTheMcp = token -> token.getAudience() == null || token.getAudience().isEmpty() ? OAuth2TokenValidatorResult.success()
        : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "this token is for something else", null));
    OAuth2TokenValidator<Jwt> accountExists = token -> {
      Integer found = jdbc.queryForObject("select count(*) from neon_auth.\"user\" where id::text = ? and banned is not true", Integer.class, token.getSubject());
      return found != null && found > 0 ? OAuth2TokenValidatorResult.success()
          : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "this account no longer exists", null));
    };
    decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(JwtValidators.createDefault(), notForTheMcp, accountExists));
    return decoder;
  }

  @Bean
  CorsConfigurationSource corsConfigurationSource(@Value("${mani.cors.allowed-origins}") List<String> origins) {
    CorsConfiguration c = new CorsConfiguration();
    c.setAllowedOrigins(origins);
    c.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS"));
    c.setAllowedHeaders(List.of("*"));
    c.setMaxAge(3600L);
    UrlBasedCorsConfigurationSource src = new UrlBasedCorsConfigurationSource();
    src.registerCorsConfiguration("/api/**", c);
    return src;
  }
}
