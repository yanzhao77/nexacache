package io.nexacache.cache;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.stats.CacheStats;
import io.nexacache.domain.EntityMeta;
import io.nexacache.exception.NexaCacheException;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * 缓存区域，对应一个 {@link io.nexacache.annotation.NexaEntity} 的完整缓存空间。
 *
 * <p>由 Caffeine 管理缓存键、实体、容量与过期时间。
 *
 * @param <T>  实体类型
 * @param <ID> 主键类型
 * @author azir
 * @since 2.0.0
 */
@Slf4j
public final class CacheRegion<T, ID> {

    private static final ScopedValue<Boolean> LOADING = ScopedValue.newInstance();

    @Getter
    private final EntityMeta<T> meta;

    private final Cache<String, T> dataLayer;
    // A write or eviction invalidates older requests without holding a lock during database I/O.
    private final Object cacheLock = new Object();
    private final Map<String, Object> writes = new HashMap<>();
    private final Map<String, CompletableFuture<Optional<T>>> loads = new HashMap<>();
    private long mutationCount;
    private volatile UnaryOperator<T> copier = UnaryOperator.identity();

    public CacheRegion(EntityMeta<T> meta) {
        this.meta = meta;

        Caffeine<Object, Object> builder = Caffeine.newBuilder()
                .maximumSize(meta.maxSize())
                .recordStats();

        if (meta.ttl() > 0) {
            builder.expireAfterWrite(meta.ttl(), meta.timeUnit());
        }

        this.dataLayer = builder.build();
    }

    // ===================== 核心 CRUD =====================

    /**
     * 为此区域配置实体副本策略。
     */
    public void configureCopier(UnaryOperator<T> copier) {
        synchronized (cacheLock) {
            this.copier = copier;
            invalidateAll();
        }
    }

    public void put(T entity) {
        Object id = meta.extractId(entity);
        if (id == null) {
            log.warn("[NexaCache] 区域[{}] 写入缓存失败：主键为 null", meta.region());
            return;
        }
        String key = meta.buildCacheKey(id);
        if (CacheTransactions.active()) {
            CacheTransactions.afterCommit(() -> evictKey(key));
            return;
        }
        synchronized (cacheLock) {
            store(key, entity);
        }
        log.debug("[NexaCache] 区域[{}] 写入缓存: key={}", meta.region(), key);
    }

    /**
     * 新增前主键可能尚未生成。期间发生缓存变更时，驱逐新主键并由下一次查询回填。
     */
    public T insert(Supplier<T> write) {
        if (CacheTransactions.active()) {
            T inserted = write.get();
            put(inserted);
            return inserted;
        }

        long beforeInsert;
        synchronized (cacheLock) {
            beforeInsert = mutationCount;
        }
        T inserted = write.get();
        Object id = meta.extractId(inserted);
        if (id == null) {
            return inserted;
        }
        String key = meta.buildCacheKey(id);
        synchronized (cacheLock) {
            if (mutationCount == beforeInsert) {
                store(key, inserted);
            } else {
                invalidate(key);
            }
        }
        return inserted;
    }

    /**
     * 根据主键从缓存中读取实体。
     */
    public Optional<T> get(ID id) {
        return Optional.ofNullable(dataLayer.getIfPresent(meta.buildCacheKey(id))).map(copier);
    }

    @FunctionalInterface
    public interface Loader<T, E extends Throwable> {
        Optional<T> load() throws E;
    }

    /**
     * 缓存未命中时，同键请求共享一次加载。驱逐后到达的请求开始新的加载。
     */
    public <E extends Throwable> Optional<T> getOrLoad(ID id, Loader<T, E> loader) throws E {
        if (CacheTransactions.active()) {
            return loader.load().map(copier);
        }
        String key = meta.buildCacheKey(id);
        T cached = dataLayer.getIfPresent(key);
        if (cached != null) {
            return Optional.of(copier.apply(cached));
        }
        CompletableFuture<Optional<T>> flight;
        boolean owner;
        synchronized (cacheLock) {
            cached = dataLayer.asMap().get(key);
            if (cached == null) {
                flight = loads.get(key);
                owner = flight == null;
                if (owner) {
                    flight = new CompletableFuture<>();
                    loads.put(key, flight);
                }
            } else {
                flight = null;
                owner = false;
            }
        }
        if (cached != null) {
            return Optional.of(copier.apply(cached));
        }
        if (!owner) {
            // Nested loaders may call another cached method that is already loading.
            return LOADING.isBound() ? loader.load().map(copier) : await(flight).map(copier);
        }
        try {
            Optional<T> loaded = ScopedValue.where(LOADING, true).call(loader::load);
            Optional<T> shared;
            synchronized (cacheLock) {
                shared = loaded.map(copier);
                if (loads.get(key) == flight) {
                    shared.filter(entity -> {
                        Object loadedId = meta.extractId(entity);
                        return loadedId != null && key.equals(meta.buildCacheKey(loadedId));
                    }).ifPresent(entity -> dataLayer.put(key, entity));
                }
            }
            flight.complete(shared);
            return loaded;
        } catch (Throwable failure) {
            flight.completeExceptionally(failure);
            throw failure;
        } finally {
            synchronized (cacheLock) {
                loads.remove(key, flight);
            }
        }
    }

    private Optional<T> await(CompletableFuture<Optional<T>> flight) {
        try {
            return flight.join();
        } catch (CompletionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw NexaCacheException.cacheAccess("共享缓存加载失败", cause);
        }
    }

    /** 在事务中只登记提交后的驱逐。普通更新可以在没有并发变更时直接回填。 */
    public T update(ID id, Supplier<T> write) {
        if (CacheTransactions.active()) {
            T updated = write.get();
            evictAfterCommit(id);
            return updated;
        }
        String key = meta.buildCacheKey(id);
        Object request = new Object();
        synchronized (cacheLock) {
            writes.put(key, request);
            loads.remove(key);
        }
        try {
            T updated = write.get();
            synchronized (cacheLock) {
                if (writes.get(key) == request) {
                    store(key, updated);
                } else {
                    invalidate(key);
                }
            }
            return updated;
        } finally {
            synchronized (cacheLock) {
                writes.remove(key, request);
            }
        }
    }

    public void evictAfterCommit(ID id) {
        CacheTransactions.afterCommit(() -> evict(id));
    }

    /**
     * 批量读取实体列表。
     *
     * @param ids 主键列表
     * @return 命中缓存的实体列表（未命中的自动跳过）
     */
    public List<T> getAll(List<ID> ids) {
        List<T> found = new ArrayList<>(ids.size());
        for (ID id : ids) {
            T entity = dataLayer.getIfPresent(meta.buildCacheKey(id));
            if (entity != null) {
                found.add(copier.apply(entity));
            }
        }
        return Collections.unmodifiableList(found);
    }

    /**
     * 根据主键驱逐缓存条目。
     */
    public void evict(ID id) {
        evictKey(meta.buildCacheKey(id));
    }

    private void evictKey(String key) {
        synchronized (cacheLock) {
            invalidate(key);
        }
    }

    // These helpers run with the cache lock held.
    private void store(String key, T entity) {
        mutationCount++;
        writes.remove(key);
        loads.remove(key);
        dataLayer.put(key, copier.apply(entity));
    }

    private void invalidate(String key) {
        mutationCount++;
        writes.remove(key);
        loads.remove(key);
        dataLayer.invalidate(key);
    }

    private void invalidateAll() {
        mutationCount++;
        writes.clear();
        loads.clear();
        dataLayer.invalidateAll();
    }

    /**
     * 清空整个缓存区域。
     */
    public void clear() {
        synchronized (cacheLock) {
            invalidateAll();
        }
        log.info("[NexaCache] 区域[{}] 已全部清空", meta.region());
    }

    // ===================== 高级特性 =====================

    /**
     * 批量预热。相同主键以最后一个实体为准；事务内仅在提交后驱逐。
     *
     * @param entities 待预热的实体列表
     */
    public void warmUp(List<T> entities) {
        if (entities == null || entities.isEmpty()) return;
        Map<String, T> batch = new LinkedHashMap<>();
        for (T entity : entities) {
            try {
                Object id = meta.extractId(entity);
                if (id != null) {
                    batch.put(meta.buildCacheKey(id), entity);
                }
            } catch (RuntimeException e) {
                log.warn("[NexaCache] 区域[{}] 跳过预热实体: {}", meta.region(), e.getMessage());
            }
        }
        if (batch.isEmpty()) return;
        if (CacheTransactions.active()) {
            CacheTransactions.afterCommit(() -> {
                synchronized (cacheLock) {
                    batch.keySet().forEach(this::invalidate);
                }
            });
            return;
        }
        synchronized (cacheLock) {
            var iterator = batch.entrySet().iterator();
            while (iterator.hasNext()) {
                var entry = iterator.next();
                try {
                    entry.setValue(Objects.requireNonNull(copier.apply(entry.getValue())));
                } catch (RuntimeException e) {
                    iterator.remove();
                    log.warn("[NexaCache] 区域[{}] 跳过预热实体: {}", meta.region(), e.getMessage());
                }
            }
            if (!batch.isEmpty()) {
                mutationCount++;
                for (String key : batch.keySet()) {
                    writes.remove(key);
                    loads.remove(key);
                }
                dataLayer.putAll(batch);
            }
        }
    }

    /**
     * 返回缓存统计快照。
     *
     * <p>利用 Caffeine 的 {@link CacheStats} record-like 特性，
     * 结合 JDK 25 的 text block 格式化输出统计信息。
     *
     * @return 格式化的统计信息字符串
     */
    public String snapshot() {
        CacheStats stats = dataLayer.stats();
        // JDK 15+ Text Blocks：多行字符串更清晰
        return """
                [NexaCache 区域统计] region=%s
                  命中次数: %d, 命中率: %.2f%%
                  未命中次数: %d, 加载次数: %d
                  驱逐次数: %d, 当前条目数: %d
                """.formatted(
                meta.region(),
                stats.hitCount(), stats.hitRate() * 100,
                stats.missCount(), stats.loadCount(),
                stats.evictionCount(), size()
        );
    }

    /**
     * 返回当前缓存条目数。
     */
    public long size() {
        return dataLayer.estimatedSize();
    }

    /**
     * 判断指定主键的缓存条目是否存在。
     */
    public boolean hasPointer(ID id) {
        return dataLayer.asMap().containsKey(meta.buildCacheKey(id));
    }
}
