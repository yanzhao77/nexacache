package io.nexacache.adapter.mybatis;

import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Signature;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.ResultHandler;
import org.apache.ibatis.session.RowBounds;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/** Skips the MyBatis namespace cache for adapter reads, including pending reads at savepoints. */
@Intercepts({
        @Signature(type = Executor.class, method = "query",
                args = {MappedStatement.class, Object.class, RowBounds.class, ResultHandler.class})
})
final class AdapterQueryCache implements Interceptor {

    private static final ScopedValue<Boolean> ADAPTER_READ = ScopedValue.newInstance();
    private final Map<MappedStatement, MappedStatement> uncached = new ConcurrentHashMap<>();

    static void install(Configuration configuration) {
        synchronized (configuration) {
            if (configuration.getInterceptors().stream().noneMatch(AdapterQueryCache.class::isInstance)) {
                configuration.addInterceptor(new AdapterQueryCache());
            }
        }
    }

    static <T> T read(Supplier<T> query) {
        return ScopedValue.where(ADAPTER_READ, true).call(query::get);
    }

    @Override
    public Object intercept(Invocation invocation) throws Throwable {
        if (ADAPTER_READ.isBound()) {
            Object[] args = invocation.getArgs();
            MappedStatement statement = (MappedStatement) args[0];
            if (statement.isUseCache() && statement.getCache() != null) {
                args[0] = uncached.computeIfAbsent(statement, AdapterQueryCache::withoutSecondLevelCache);
            }
        }
        return invocation.proceed();
    }

    private static MappedStatement withoutSecondLevelCache(MappedStatement statement) {
        return new MappedStatement.Builder(statement.getConfiguration(), statement.getId(),
                statement.getSqlSource(), statement.getSqlCommandType())
                .resource(statement.getResource())
                .parameterMap(statement.getParameterMap())
                .resultMaps(statement.getResultMaps())
                .fetchSize(statement.getFetchSize())
                .timeout(statement.getTimeout())
                .statementType(statement.getStatementType())
                .resultSetType(statement.getResultSetType())
                .cache(statement.getCache())
                .flushCacheRequired(statement.isFlushCacheRequired())
                .useCache(false)
                .resultOrdered(statement.isResultOrdered())
                .keyGenerator(statement.getKeyGenerator())
                .keyProperty(join(statement.getKeyProperties()))
                .keyColumn(join(statement.getKeyColumns()))
                .databaseId(statement.getDatabaseId())
                .lang(statement.getLang())
                .resultSets(join(statement.getResultSets()))
                .dirtySelect(statement.isDirtySelect())
                .build();
    }

    private static String join(String[] values) {
        return values == null ? null : String.join(",", values);
    }
}
