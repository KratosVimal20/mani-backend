package app.mani.api.config;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.net.URI;
import javax.sql.DataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/** Builds the Neon Postgres connection from the DATABASE_URL style variables that `neon init` writes to .env.local. */
@Configuration
public class DataSourceConfig {

  @Bean
  DataSource dataSource(Environment env) {
    // The direct (unpooled) URL suits a long-running server with its own pool.
    String raw = clean(env.getProperty("DATABASE_URL_UNPOOLED"));
    if (raw.isEmpty()) raw = clean(env.getProperty("DATABASE_URL"));
    if (raw.isEmpty()) {
      throw new IllegalStateException("No database configured. Set DATABASE_URL (run `neon init`, which writes .env.local at the repo root).");
    }

    URI uri = URI.create(raw.replaceFirst("^postgres(ql)?://", "http://"));
    String[] user = uri.getUserInfo() == null ? new String[] { "", "" } : uri.getUserInfo().split(":", 2);
    int port = uri.getPort() > 0 ? uri.getPort() : 5432;

    HikariConfig c = new HikariConfig();
    c.setJdbcUrl("jdbc:postgresql://" + uri.getHost() + ":" + port + uri.getPath() + "?sslmode=" + env.getProperty("MANI_DB_SSLMODE", "require")); // Neon needs TLS; CI's throwaway Postgres has none
    c.setUsername(user[0]);
    c.setPassword(user.length > 1 ? user[1] : "");
    c.setMaximumPoolSize(5);
    c.setMinimumIdle(0);
    c.setConnectionTimeout(30_000); // a sleeping Neon compute needs a moment to wake
    c.setPoolName("mani");
    return new HikariDataSource(c);
  }

  private static String clean(String v) {
    if (v == null) return "";
    v = v.trim();
    if (v.length() > 1 && (v.startsWith("\"") && v.endsWith("\"") || v.startsWith("'") && v.endsWith("'"))) v = v.substring(1, v.length() - 1);
    return v;
  }
}
