package io.nexacache.demo.config;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class ProductSchema implements ApplicationRunner {

    private final JdbcTemplate jdbc;

    public ProductSchema(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments args) {
        initialize();
    }

    public void initialize() {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS product (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL,
                    price REAL NOT NULL,
                    stock INTEGER NOT NULL DEFAULT 0,
                    category TEXT,
                    version INTEGER NOT NULL DEFAULT 0
                )
                """);
        boolean hasVersion = jdbc.queryForList("PRAGMA table_info(product)").stream()
                .anyMatch(column -> "version".equalsIgnoreCase((String) column.get("name")));
        if (!hasVersion) {
            jdbc.execute("ALTER TABLE product ADD COLUMN version INTEGER NOT NULL DEFAULT 0");
        }
    }
}
