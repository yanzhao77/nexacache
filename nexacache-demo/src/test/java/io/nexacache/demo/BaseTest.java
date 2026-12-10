package io.nexacache.demo;

import io.nexacache.api.NexaTemplate;
import io.nexacache.demo.config.ProductSchema;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * Demo 集成测试基类。
 * 每个测试方法执行前重建 product 表，保证测试隔离。
 */
@SpringBootTest
@ActiveProfiles("test")
public abstract class BaseTest {

    @Autowired
    protected JdbcTemplate jdbcTemplate;

    @Autowired
    protected NexaTemplate nexaTemplate;

    @Autowired
    protected ProductSchema productSchema;

    @BeforeEach
    void setUp() {
        // 每次测试前清空缓存，防止跨测试数据污染
        nexaTemplate.clearAll();
        jdbcTemplate.execute("DROP TABLE IF EXISTS product");
        productSchema.initialize();
    }
}
