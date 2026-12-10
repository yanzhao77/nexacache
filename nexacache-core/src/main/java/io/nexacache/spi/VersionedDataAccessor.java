package io.nexacache.spi;

/** Optional support for database-backed optimistic locking. */
public interface VersionedDataAccessor<T, ID> extends DataAccessor<T, ID> {

    long versionOf(T entity);

    /** Copies the entity, including its version and mutable fields. */
    T copy(T entity);

    /**
     * Optionally publishes a committed version to a caller-owned entity after a transactional rewrite.
     * The default leaves the caller's version unchanged until the entity is reloaded.
     */
    default void setCommittedVersion(T entity, long version) {
    }

    /**
     * Atomically updates by primary key and expected version, incrementing the stored version.
     * On success, the adapter also sets the new version on the supplied entity.
     */
    int updateIfVersion(T entity, long expectedVersion);
}
