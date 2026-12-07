package app.mani.api.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class WebConfig implements WebMvcConfigurer {
  @Value("${mani.cors.allowed-origins}")
  private String[] origins;

  @Override
  public void addCorsMappings(CorsRegistry r) {
    r.addMapping("/api/**").allowedOrigins(origins).allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS").allowedHeaders("*").maxAge(3600);
  }

  /** Optional shared-secret guard so a publicly hosted API is not wide open. Disabled when mani.api-key is empty. */
  @Component
  static class ApiKeyFilter extends OncePerRequestFilter {
    @Value("${mani.api-key:}")
    private String key;

    @Override
    protected boolean shouldNotFilter(HttpServletRequest req) {
      return key.isBlank() || "OPTIONS".equals(req.getMethod()) || !req.getRequestURI().startsWith("/api/") || req.getRequestURI().equals("/api/health");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
      String sent = req.getHeader("X-API-Key");
      boolean ok = sent != null && MessageDigest.isEqual(sent.getBytes(StandardCharsets.UTF_8), key.getBytes(StandardCharsets.UTF_8));
      if (!ok) {
        res.setStatus(401);
        res.setContentType("application/json");
        res.getWriter().write("{\"error\":\"missing or wrong X-API-Key\"}");
        return;
      }
      chain.doFilter(req, res);
    }
  }
}
