package com.helio.goldenrecord;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

@SpringBootApplication
public class Application {
    public static void main(String[] args) {
        useDatabaseUrl(System.getenv("DATABASE_URL"));
        SpringApplication.run(Application.class, args);
    }

    /** Hosts such as Render give one postgresql://user:password@host:port/db string. JDBC needs the parts. */
    static void useDatabaseUrl(String url) {
        if (url == null || url.isBlank()) return;
        URI u = URI.create(url);
        String[] login = u.getRawUserInfo().split(":", 2);
        System.setProperty("DB_HOST", u.getHost());
        System.setProperty("DB_PORT", String.valueOf(u.getPort() == -1 ? 5432 : u.getPort()));
        System.setProperty("DB_NAME", u.getPath().substring(1));
        System.setProperty("DB_USER", URLDecoder.decode(login[0], StandardCharsets.UTF_8));
        System.setProperty("DB_PASSWORD", URLDecoder.decode(login[1], StandardCharsets.UTF_8));
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
