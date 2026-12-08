package ai.chat2db.spi.sql;

import ai.chat2db.community.domain.api.model.result.snapshot.ResultCursorHold;
import ai.chat2db.spi.model.datasource.ConnectInfo;
import lombok.extern.slf4j.Slf4j;

import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

@Slf4j
public final class ResultCursorLeaseRegistry {

    static final int MAX_LEASES = 4;

    static final long IDLE_TIMEOUT_MS = 5 * 60 * 1000L;

    private static final long SWEEP_INTERVAL_MS = 60 * 1000L;

    private static final ThreadLocal<Scope> CURRENT_SCOPE = new ThreadLocal<>();

    private static final ThreadLocal<Integer> EXECUTION_DEPTH = new ThreadLocal<>();

    private static final Map<String, Lease> LEASES = new ConcurrentHashMap<>();

    static {
        Thread sweeper = new Thread(ResultCursorLeaseRegistry::sweepForever, "chat2db-cursor-lease-sweeper");
        sweeper.setDaemon(true);
        sweeper.start();
    }

    private ResultCursorLeaseRegistry() {
    }

    public static void begin(ConnectInfo connectInfo, Statement statement) {
        Scope scope = CURRENT_SCOPE.get();
        if (scope == null || scope.connectInfo != connectInfo) {
            finishAnnouncedCursor();
            CURRENT_SCOPE.set(new Scope(connectInfo, statement));
            return;
        }
        scope.announce(statement);
    }

    public static void enterExecution() {
        Integer depth = EXECUTION_DEPTH.get();
        EXECUTION_DEPTH.set(depth == null ? 1 : depth + 1);
    }

    public static void exitExecution() {
        Integer depth = EXECUTION_DEPTH.get();
        if (depth == null || depth <= 1) {
            EXECUTION_DEPTH.remove();
            end();
            return;
        }
        EXECUTION_DEPTH.set(depth - 1);
    }

    public static boolean isInExecution() {
        Integer depth = EXECUTION_DEPTH.get();
        return depth != null && depth > 0;
    }

    public static void end() {
        CURRENT_SCOPE.remove();
    }

    static void finishAnnouncedCursor() {
        Scope scope = CURRENT_SCOPE.get();
        if (scope == null) {
            return;
        }
        CURRENT_SCOPE.remove();
        if (scope.liveLease() != null) {
            return;
        }
        for (Statement statement : scope.statements) {
            try {
                statement.close();
            } catch (Exception e) {
                log.warn("Failed to close the announced cursor: {}", e.getMessage());
            }
        }
    }

    public static boolean isCursorAnnounced(Statement statement) {
        Scope scope = CURRENT_SCOPE.get();
        return scope != null && scope.holds(statement);
    }

    public static boolean isPinned() {
        Scope scope = CURRENT_SCOPE.get();
        return scope != null && scope.liveLease() != null;
    }

    public static ResultCursorHold holdForCurrentExecution() {
        Scope scope = CURRENT_SCOPE.get();
        if (scope == null || scope.connectInfo == null || scope.statements.isEmpty()) {
            return null;
        }
        synchronized (LEASES) {
            Lease lease = scope.liveLease();
            if (lease == null) {
                if (LEASES.size() >= MAX_LEASES) {
                    log.warn("No cursor lease available, {} are already open", LEASES.size());
                    return null;
                }
                lease = new Lease(UUID.randomUUID().toString(), scope.connectInfo, scope.statements);
                scope.lease = lease;
                LEASES.put(lease.getId(), lease);
            }
            lease.touch();
            lease.hold();
            return new LeaseHold(lease);
        }
    }

    static boolean isHeld(ConnectInfo connectInfo) {
        for (Lease lease : LEASES.values()) {
            if (lease.getConnectInfo() == connectInfo && !lease.isClosed()) {
                return true;
            }
        }
        return false;
    }

    public static void releaseAll() {
        for (Lease lease : new ArrayList<>(LEASES.values())) {
            closeLease(lease);
        }
    }

    static int evictIdle(long now) {
        int closed = 0;
        for (Lease lease : new ArrayList<>(LEASES.values())) {
            if (!lease.isClosed() && now - lease.getLastActivityAt() > IDLE_TIMEOUT_MS && closeLease(lease)) {
                closed++;
            }
        }
        return closed;
    }

    static int openLeases() {
        return LEASES.size();
    }

    private static boolean closeLease(Lease lease) {
        if (!lease.markClosed()) {
            return false;
        }
        ConnectInfo connectInfo = lease.getConnectInfo();
        log.debug("Closing the cursor lease of {}", connectInfo.getKey());
        for (Statement statement : lease.getStatements()) {
            try {
                statement.close();
            } catch (Exception e) {
                log.warn("Failed to close the leased statement: {}", e.getMessage());
            }
        }
        boolean closeConnection;
        synchronized (LEASES) {
            LEASES.remove(lease.getId());
            closeConnection = !isHeld(connectInfo);
        }
        if (closeConnection) {
            ConnectionPool.close(connectInfo);
        }
        return true;
    }

    private static void sweepForever() {
        while (true) {
            try {
                Thread.sleep(SWEEP_INTERVAL_MS);
                evictIdle(System.currentTimeMillis());
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                log.warn("Failed to sweep cursor leases", e);
            }
        }
    }

    private static final class Scope {

        private final ConnectInfo connectInfo;
        private final List<Statement> statements = new ArrayList<>();
        private Lease lease;

        private Scope(ConnectInfo connectInfo, Statement statement) {
            this.connectInfo = connectInfo;
            announce(statement);
        }

        private void announce(Statement statement) {
            if (holds(statement)) {
                return;
            }
            statements.add(statement);
            Lease open = liveLease();
            if (open != null) {
                open.addStatement(statement);
            }
        }

        private boolean holds(Statement statement) {
            for (Statement announced : statements) {
                if (announced == statement) {
                    return true;
                }
            }
            return false;
        }

        private Lease liveLease() {
            return lease != null && !lease.isClosed() && LEASES.containsKey(lease.getId()) ? lease : null;
        }
    }

    private static final class Lease {

        private final String id;
        private final ConnectInfo connectInfo;
        private final List<Statement> statements = new CopyOnWriteArrayList<>();
        private final AtomicInteger holds = new AtomicInteger();
        private final AtomicLong lastActivityAt = new AtomicLong(System.currentTimeMillis());
        private final AtomicBoolean closed = new AtomicBoolean();

        private Lease(String id, ConnectInfo connectInfo, List<Statement> statements) {
            this.id = id;
            this.connectInfo = connectInfo;
            this.statements.addAll(statements);
        }

        private String getId() {
            return id;
        }

        private ConnectInfo getConnectInfo() {
            return connectInfo;
        }

        private List<Statement> getStatements() {
            return statements;
        }

        private void addStatement(Statement statement) {
            statements.add(statement);
        }

        private long getLastActivityAt() {
            return lastActivityAt.get();
        }

        private void touch() {
            lastActivityAt.set(System.currentTimeMillis());
        }

        private void hold() {
            holds.incrementAndGet();
        }

        private boolean drop() {
            touch();
            return holds.decrementAndGet() <= 0;
        }

        private boolean markClosed() {
            return closed.compareAndSet(false, true);
        }

        private boolean isClosed() {
            return closed.get();
        }
    }

    private static final class LeaseHold implements ResultCursorHold {

        private final Lease lease;
        private final AtomicBoolean closed = new AtomicBoolean();

        private LeaseHold(Lease lease) {
            this.lease = lease;
        }

        @Override
        public void touch() {
            if (!closed.get() && !lease.isClosed()) {
                lease.touch();
            }
        }

        @Override
        public boolean isAlive() {
            return !closed.get() && !lease.isClosed() && LEASES.containsKey(lease.getId());
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            if (lease.drop()) {
                closeLease(lease);
            }
        }
    }
}
