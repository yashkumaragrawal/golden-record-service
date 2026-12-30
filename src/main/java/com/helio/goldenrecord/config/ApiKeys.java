package com.helio.goldenrecord.config;

import com.helio.goldenrecord.ingest.Hashes;
import java.util.HashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Reads tenant:ROLE:key entries from the environment and keeps only key hashes in memory. */
@Component
public class ApiKeys implements ApplicationRunner {
    private static final int MIN_KEY_LENGTH = 16;

    private final Map<String, Caller> byHash = new HashMap<>();
    private final JdbcClient db;

    public ApiKeys(@Value("${app.api-keys}") String config, JdbcClient db) {
        this.db = db;
        for (String entry : config.split(",")) {
            if (entry.isBlank()) continue;
            String[] p = entry.strip().split(":", 3);
            if (p.length != 3 || p[0].isBlank() || p[2].length() < MIN_KEY_LENGTH) {
                throw new IllegalStateException("API_KEYS entries must be tenant:ROLE:key with a key of 16+ chars");
            }
            byHash.put(Hashes.sha256(p[2]), new Caller(p[0], Caller.Role.valueOf(p[1])));
        }
    }

    public Caller find(String key) {
        return key == null ? null : byHash.get(Hashes.sha256(key));
    }

    @Override
    public void run(ApplicationArguments args) {
        byHash.values().stream().map(Caller::tenant).distinct().forEach(t ->
                db.sql("INSERT INTO tenant (tenant_id) VALUES (?) ON CONFLICT DO NOTHING").param(t).update());
    }
}
