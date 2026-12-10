package io.nexacache.api;

import io.nexacache.cache.CacheRegion;
import io.nexacache.cache.CacheRegistry;
import io.nexacache.cache.CacheTransactions;
import io.nexacache.exception.NexaCacheException;
import io.nexacache.recordset.RecordSetSession;
import io.nexacache.spi.DataAccessor;
import io.nexacache.spi.VersionedDataAccessor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * NexaCache 核心门面，提供两套编程式缓存操作 API：
 *
 * <ul>
 *   <li><b>简洁 API</b>（{@link #opsForEntity(Class)}）：适合常规 CRUD 场景，
 *       一行代码完成缓存感知的增删改查。</li>
 *   <li><b>记录集高级 API</b>（{@link #opsForRecordSet(Class)}）：适合需要游标导航、
 *       逐条遍历或精细控制缓存生命周期的场景，提供 START/OPEN/READ/NEXT/PREV/
 *       REWRITE/DELETE/CLOSE 等数据库游标风格操作。</li>
 * </ul>
 *
 * <p><b>JDK 25 改造要点：</b>
 * <ul>
 *   <li><b>Pattern Matching for instanceof（JEP 394）</b>：accessor 查找时使用模式匹配</li>
 *   <li><b>Sealed Exception（JEP 409）</b>：抛出精确的异常子类型</li>
 *   <li><b>Text Blocks（JDK 15+）</b>：Javadoc 示例代码更清晰</li>
 * </ul>
 *
 * <p>简洁 API 示例：
 * <pre>{@code
 * // 查询（优先走缓存）
 * Optional<User> user = nexaTemplate.opsForEntity(User.class).findById(1L);
 *
 * // 写入（持久化 + 更新缓存）
 * nexaTemplate.opsForEntity(User.class).save(user);
 *
 * // 批量查询缓存
 * List<User> users = nexaTemplate.opsForEntity(User.class).findAll(ids);
 * }</pre>
 *
 * <p>记录集高级 API 示例：
 * <pre>{@code
 * try (var rs = nexaTemplate.opsForRecordSet(Product.class)) {
 *     rs.start(1L);
 *     Product p = rs.read().orElseThrow();
 *     p.setPrice(new BigDecimal("199.9"));
 *     rs.rewrite(p);  // 带乐观锁更新
 * }
 * }</pre>
 *
 * @author azir
 * @since 2.0.0
 */
@Slf4j
public class NexaTemplate {

    private final CacheRegistry registry;
    private final Map<Class<?>, DataAccessor<?, ?>> accessorMap;

    /** 操作对象缓存，避免重复创建 */
    private final ConcurrentHashMap<Class<?>, EntityOps<?, ?>> opsCache = new ConcurrentHashMap<>();

    public NexaTemplate(CacheRegistry registry, Map<Class<?>, DataAccessor<?, ?>> accessorMap) {
        this.registry = registry;
        this.accessorMap = accessorMap;
        accessorMap.values().forEach(this::configureCopier);
    }

    private <T, ID> void configureCopier(DataAccessor<T, ID> accessor) {
        if (accessor instanceof VersionedDataAccessor<T, ID> versioned) {
            registry.configureCopier(accessor.entityType(), versioned::copy);
        }
    }

    // ===================== 简洁 API =====================

    /**
     * 获取指定实体类型的简洁操作对象（CRUD + 缓存协调）。
     */
    @SuppressWarnings("unchecked")
    public <T, ID> EntityOps<T, ID> opsForEntity(Class<T> entityClass) {
        return (EntityOps<T, ID>) opsCache.computeIfAbsent(entityClass, clazz -> {
            CacheRegion<T, ID> region = registry.getRegion(entityClass);
            // JEP 394: Pattern Matching for instanceof — 替代传统强转
            if (!(accessorMap.get(entityClass) instanceof DataAccessor<?, ?> raw)) {
                throw new NexaCacheException.DataAccessException(
                        "未找到实体类 [" + entityClass.getName() + "] 对应的 DataAccessor，请检查适配器配置");
            }
            DataAccessor<T, ID> accessor = (DataAccessor<T, ID>) raw;
            return new EntityOps<>(region, accessor);
        });
    }

    // ===================== 记录集高级 API =====================

    /**
     * 获取指定实体类型的记录集会话（游标风格高级操作）。
     * 推荐配合 try-with-resources 使用，确保游标资源自动释放。
     */
    @SuppressWarnings("unchecked")
    public <T, ID> RecordSetSession<T, ID> opsForRecordSet(Class<T> entityClass) {
        CacheRegion<T, ID> region = registry.getRegion(entityClass);
        // JEP 394: Pattern Matching for instanceof
        if (!(accessorMap.get(entityClass) instanceof DataAccessor<?, ?> raw)) {
            throw new NexaCacheException.DataAccessException(
                    "未找到实体类 [" + entityClass.getName() + "] 对应的 DataAccessor，请检查适配器配置");
        }
        DataAccessor<T, ID> accessor = (DataAccessor<T, ID>) raw;
        return new RecordSetSession<>(region, accessor);
    }

    // ===================== 通用操作 =====================

    /**
     * 注册 DataAccessor（通常由 Spring 自动装配完成）。
     */
    public <T, ID> void registerAccessor(DataAccessor<T, ID> accessor) {
        configureCopier(accessor);
        accessorMap.put(accessor.entityType(), accessor);
        opsCache.remove(accessor.entityType());
        log.info("[NexaCache] 注册 DataAccessor: {}", accessor.entityType().getSimpleName());
    }

    /**
     * 清空所有缓存区域。
     */
    public void clearAll() {
        registry.clearAll();
    }

    /**
     * 输出所有区域的统计快照（用于监控和调试）。
     */
    public String stats() {
        return registry.allSnapshots();
    }

    // ===================== 简洁操作内部类 =====================

    /**
     * 针对特定实体类型的简洁操作封装，提供 CRUD + 缓存协调。
     *
     * <p><b>JDK 25 改造要点：</b>
     * <ul>
     *   <li>{@link #save(Object)} 使用 {@code var} 局部变量类型推断（JDK 10+）</li>
     * </ul>
     */
    @Slf4j
    @RequiredArgsConstructor
    public static final class EntityOps<T, ID> {

        private final CacheRegion<T, ID> region;
        private final DataAccessor<T, ID> accessor;

        /**
         * 根据主键查询（优先从缓存读取，未命中则查库并回填缓存）。
         */
        public Optional<T> findById(ID id) {
            return region.getOrLoad(id, () -> accessor.findById(id));
        }

        /**
         * 批量返回缓存命中的实体。事务内按主键查库。
         *
         * @param ids 主键列表
         * @return 找到的实体列表
         */
        public List<T> findAll(List<ID> ids) {
            if (CacheTransactions.active()) {
                return ids.stream().map(accessor::findById).flatMap(Optional::stream).toList();
            }
            return region.getAll(ids);
        }

        /**
         * 写入实体。事务提交后驱逐缓存，带版本的普通更新会在下一次读取时回填。
         * 若主键为 null，则执行 INSERT 并回填自增主键；否则执行 UPDATE。
         */
        @SuppressWarnings("unchecked")
        public T save(T entity) {
            ID id = (ID) region.getMeta().extractId(entity);
            if (id == null) {
                region.insert(() -> {
                    DataAccessor.requireSingleWrite(accessor.insert(entity), "INSERT");
                    return entity;
                });
            } else if (accessor instanceof VersionedDataAccessor<?, ?>) {
                DataAccessor.requireSingleWrite(accessor.update(entity), "UPDATE id=" + id);
                region.evictAfterCommit(id);
            } else {
                region.update(id, () -> {
                    DataAccessor.requireSingleWrite(accessor.update(entity), "UPDATE id=" + id);
                    return entity;
                });
            }
            return entity;
        }

        /**
         * 根据主键删除（数据库删除 + 缓存驱逐）。
         */
        public void deleteById(ID id) {
            accessor.deleteById(id);
            region.evictAfterCommit(id);
            log.debug("[NexaCache] DELETE 完成: region={}, id={}", region.getMeta().region(), id);
        }

        /**
         * 将实体加载到缓存（仅缓存，不操作数据库）。适用于缓存预热场景。
         */
        public void load(T entity) {
            region.put(entity);
        }

        /**
         * 批量预热缓存。
         *
         * @param entities 待预热的实体列表
         */
        public void warmUp(List<T> entities) {
            region.warmUp(entities);
        }

        /**
         * 驱逐指定主键的缓存（不操作数据库）。
         */
        public void evict(ID id) {
            region.evict(id);
        }

        /**
         * 判断指定主键的缓存条目是否存在。
         */
        public boolean hasPointer(ID id) {
            return region.hasPointer(id);
        }

        /**
         * 返回当前缓存区域的估算条目数。
         */
        public long cacheSize() {
            return region.size();
        }

        /**
         * 返回当前区域的统计快照。
         */
        public String snapshot() {
            return region.snapshot();
        }
    }
}
