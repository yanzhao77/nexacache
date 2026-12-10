package io.nexacache.demo.config;

import io.nexacache.adapter.mybatis.AbstractMyBatisAccessor;
import io.nexacache.demo.entity.Product;
import io.nexacache.demo.mapper.ProductMapper;
import io.nexacache.spi.VersionedDataAccessor;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.stereotype.Component;

/**
 * Product 实体的 MyBatis 数据访问适配器。
 * 通过 ProductMapper 提供带版本的更新。
 *
 * @author azir
 */
@Component
public class ProductAccessor extends AbstractMyBatisAccessor<Product, Long>
        implements VersionedDataAccessor<Product, Long> {

    private final ProductMapper mapper;

    public ProductAccessor(SqlSessionTemplate sqlSession, ProductMapper mapper) {
        super(sqlSession, Product.class, ProductMapper.class);
        this.mapper = mapper;
    }

    @Override
    public long versionOf(Product product) {
        return product.getVersion();
    }

    @Override
    public void setCommittedVersion(Product product, long version) {
        product.setVersion(version);
    }

    @Override
    public Product copy(Product product) {
        return product.toBuilder().build();
    }

    @Override
    public int insert(Product product) {
        int rows = super.insert(product);
        if (rows == 1) {
            product.setVersion(0);
        }
        return rows;
    }

    @Override
    public int updateIfVersion(Product product, long expectedVersion) {
        int rows = mapper.updateIfVersion(product, expectedVersion);
        if (rows == 1) {
            product.setVersion(expectedVersion + 1);
        }
        return rows;
    }
}
