package io.nexacache.cache;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

public final class CacheTransactions {

    private CacheTransactions() {
    }

    public static boolean active() {
        return TransactionSynchronizationManager.isActualTransactionActive();
    }

    static void afterCommit(Runnable action) {
        if (!active()) {
            action.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                action.run();
            }
        });
    }

    public static void afterRollback(Runnable action) {
        if (active()) {
            TransactionSynchronizationManager.registerSynchronization(new WorkCompletion(null, action));
        }
    }

    public static void afterWorkCommit(Runnable action) {
        if (!active()) {
            action.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new WorkCompletion(action, null));
    }

    private static final class WorkCompletion implements TransactionSynchronization {
        private final Runnable commit;
        private final Runnable rollback;
        private final Set<Object> laterSavepoints = Collections.newSetFromMap(new IdentityHashMap<>());
        private boolean rolledBack;

        private WorkCompletion(Runnable commit, Runnable rollback) {
            this.commit = commit;
            this.rollback = rollback;
        }

        @Override
        public void savepoint(Object savepoint) {
            laterSavepoints.add(savepoint);
        }

        @Override
        public void savepointRollback(Object savepoint) {
            // Rolling back a savepoint created later preserves the work already done.
            if (!laterSavepoints.contains(savepoint)) {
                rollBack();
            }
        }

        @Override
        public void afterCommit() {
            if (!rolledBack && commit != null) {
                commit.run();
            }
        }

        @Override
        public void afterCompletion(int status) {
            if (status != STATUS_COMMITTED) {
                rollBack();
            }
        }

        private void rollBack() {
            if (!rolledBack && rollback != null) {
                rollback.run();
            }
            rolledBack = true;
        }
    }
}
