package ai.chat2db.community.domain.core.impl.task.imports;

import ai.chat2db.community.domain.api.model.task.TaskCancelledException;
import ai.chat2db.community.domain.api.model.task.TaskErrorCode;
import ai.chat2db.community.domain.api.model.task.TaskExecutionException;
import ai.chat2db.community.tools.model.Context;
import ai.chat2db.community.tools.util.ContextUtils;
import ai.chat2db.community.domain.api.service.task.TaskExecutionContext;
import ai.chat2db.community.domain.core.impl.task.AdaptiveBatchSizer;
import ai.chat2db.community.domain.core.impl.task.AdaptiveConcurrencyGate;
import ai.chat2db.spi.DefaultSQLExecutor;
import ai.chat2db.spi.model.datasource.ConnectInfo;
import ai.chat2db.spi.sql.Chat2DBContext;
import ai.chat2db.spi.sql.ConnectionPool;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import java.util.function.Consumer;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.LongAdder;

@Slf4j
public final class ImportRowBatcher implements AutoCloseable {

    private static final int FAST_MODE_BATCH_ROWS = 20_000;

    private static final int QUEUE_CAPACITY = 4;

    private static final long MAX_BATCH_CHARS = 2L * 1024 * 1024;

    private static final long ESTIMATED_VALUE_CHARS = 16L;

    private static final int BASE_WORKERS = 4;

    private final TaskExecutionContext context;

    private final ConnectInfo connectInfo;

    private final Context requestContext;

    private final Consumer<String> statementGuard;

    private final Map<String, String> loggingContext;

    private long bufferedChars;

    private final ImportProgressReporter progressReporter;

    private final AdaptiveBatchSizer batchSizer;

    private final LongAdder importedCount = new LongAdder();

    private final LongAdder consumedRows = new LongAdder();

    private final ImportCheckpointWatermark checkpointWatermark = new ImportCheckpointWatermark();

    private final ImportCheckpointWriter checkpoints;

    private final ImportErrorRecorder errors;

    private final List<List<Object>> bufferedParameterRows = new ArrayList<>(FAST_MODE_BATCH_ROWS);

    private final List<Long> bufferedRowNumbers = new ArrayList<>(FAST_MODE_BATCH_ROWS);

    private int bufferedConsumedRows;

    private String bufferedSqlTemplate;

    private long firstBufferedRow;

    private volatile int workerCount;

    private final List<BlockingQueue<PendingBatch>> queues;

    private final ExecutorService workerPool;

    private final Object workerGrowthLock = new Object();

    private final AtomicBoolean closing = new AtomicBoolean();

    private final AdaptiveConcurrencyGate gate;

    private final AtomicBoolean aborted = new AtomicBoolean();

    private final AtomicReference<Throwable> failure = new AtomicReference<>();

    private final AtomicInteger inFlightBatches = new AtomicInteger();

    private final AtomicInteger peakInFlightBatches = new AtomicInteger();

    private final Object quiesceMonitor = new Object();

    private long submittedBatches;

    private final long createdNanos = System.nanoTime();

    private volatile long totalImportNanos;

    public ImportRowBatcher(TaskExecutionContext context) {
        this(context, null, null);
    }

    public ImportRowBatcher(TaskExecutionContext context, ImportCheckpointWriter checkpoints,
            ImportErrorRecorder errors) {
        this(context, checkpoints, errors, 0L);
    }

    public ImportRowBatcher(TaskExecutionContext context, ImportCheckpointWriter checkpoints,
            ImportErrorRecorder errors, long resumeOffset) {
        this(context, machineThreadCeiling(), runnable -> {
            Thread thread = new Thread(runnable, "chat2db-import-" + context.taskId());
            thread.setDaemon(true);
            return thread;
        }, checkpoints, errors, resumeOffset);
    }

    ImportRowBatcher(TaskExecutionContext context, int maxWorkers, ThreadFactory threadFactory) {
        this(context, maxWorkers, threadFactory, null, null, 0L);
    }

    ImportRowBatcher(TaskExecutionContext context, int maxWorkers, ThreadFactory threadFactory,
            ImportCheckpointWriter checkpoints, ImportErrorRecorder errors) {
        this(context, maxWorkers, threadFactory, checkpoints, errors, 0L);
    }

    ImportRowBatcher(TaskExecutionContext context, int maxWorkers, ThreadFactory threadFactory,
            ImportCheckpointWriter checkpoints, ImportErrorRecorder errors, long resumeOffset) {
        this.checkpoints = checkpoints;
        this.errors = errors;
        this.context = context;
        this.progressReporter = new ImportProgressReporter(context, null, resumeOffset);
        this.connectInfo = Chat2DBContext.getConnectInfo();
        this.requestContext = ContextUtils.queryContext();
        this.statementGuard = Chat2DBContext.captureStatementGuard();
        this.loggingContext = MDC.getCopyOfContextMap();
        this.batchSizer = new AdaptiveBatchSizer(FAST_MODE_BATCH_ROWS);
        int requestedWorkers = effectiveWorkerCount(connectInfo, maxWorkers);
        List<BlockingQueue<PendingBatch>> builtQueues = null;
        AdaptiveConcurrencyGate builtGate = null;
        ExecutorService builtPool = null;
        if (requestedWorkers > 1) {
            try {
                builtQueues = new CopyOnWriteArrayList<>();
                for (int index = 0; index < requestedWorkers; index++) {
                    builtQueues.add(new ArrayBlockingQueue<>(QUEUE_CAPACITY));
                }
                builtGate = AdaptiveConcurrencyGate.create(requestedWorkers, maxWorkers);
                builtPool = Executors.newCachedThreadPool(threadFactory);
            } catch (Throwable parallelStartupFailure) {
                // Keep fast-mode batching on the calling thread if parallel infrastructure fails.
                log.warn("Parallel import infrastructure failed to start; degrading to serial execution",
                        parallelStartupFailure);
                if (builtPool != null) {
                    builtPool.shutdownNow();
                }
                builtQueues = null;
                builtGate = null;
                builtPool = null;
                requestedWorkers = 1;
            }
        }
        this.workerCount = requestedWorkers;
        this.queues = builtQueues;
        this.gate = builtGate;
        this.workerPool = builtPool;
        if (this.workerPool != null) {
            try {
                for (int index = 0; index < this.workerCount; index++) {
                    int workerIndex = index;
                    this.workerPool.execute(() -> runWorker(workerIndex));
                }
            } catch (RuntimeException | Error startupFailure) {
                this.workerPool.shutdownNow();
                boolean interrupted = false;
                while (!this.workerPool.isTerminated()) {
                    try {
                        this.workerPool.awaitTermination(200L, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException e) {
                        interrupted = true;
                        this.workerPool.shutdownNow();
                    }
                }
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
                throw startupFailure;
            }
        }
    }

    public void accept(long fileRowNumber, String sqlTemplate, List<Object> parameters) {
        try {
            acceptRow(fileRowNumber, sqlTemplate, parameters);
        } catch (RuntimeException | Error taskFailure) {
            recordFailure(taskFailure);
            throw taskFailure;
        }
    }

    public void acceptRejectedRow() {
        try {
            context.checkCancelled();
            throwIfFailed();
            bufferedConsumedRows++;
            if (bufferedConsumedRows >= batchSizer.batchSize()) {
                flushBufferedBatch();
            }
        } catch (RuntimeException | Error taskFailure) {
            recordFailure(taskFailure);
            throw taskFailure;
        }
    }

    private void acceptRow(long fileRowNumber, String sqlTemplate, List<Object> parameters) {
        context.checkCancelled();
        throwIfFailed();
        long rowChars = estimatedChars(parameters);
        if (!bufferedParameterRows.isEmpty() && bufferedChars + rowChars > MAX_BATCH_CHARS) {
            flushBufferedBatch();
        }
        if (bufferedParameterRows.isEmpty()) {
            firstBufferedRow = fileRowNumber;
            bufferedSqlTemplate = sqlTemplate;
        }
        bufferedParameterRows.add(parameters == null ? List.of() : parameters);
        bufferedRowNumbers.add(fileRowNumber);
        bufferedConsumedRows++;
        bufferedChars += rowChars;
        if (bufferedParameterRows.size() >= batchSizer.batchSize()
                || bufferedConsumedRows >= batchSizer.batchSize()
                || bufferedChars >= MAX_BATCH_CHARS) {
            flushBufferedBatch();
        }
    }

    /** Payload estimate of one parameter row, so the byte budget still bounds the batch. */
    private static long estimatedChars(List<Object> parameters) {
        if (parameters == null || parameters.isEmpty()) {
            return 0L;
        }
        long chars = 0L;
        for (Object parameter : parameters) {
            if (parameter instanceof CharSequence text) {
                chars += text.length();
            } else if (parameter instanceof byte[] bytes) {
                chars += bytes.length;
            } else {
                chars += ESTIMATED_VALUE_CHARS;
            }
        }
        return chars;
    }

    public long importedRows() {
        return importedCount.sum();
    }

    public int finalBatchSize() {
        return batchSizer.batchSize();
    }

    public int gatePermits() {
        return gate == null ? 1 : gate.availablePermits();
    }

    public long elapsedNanos() {
        return totalImportNanos;
    }

    public record ImportTuningSnapshot(int workers, long batches, long rows, long nanos,
            int batchSize, int gatePermits, int peakInFlightBatches) { }

    private static final AtomicReference<ImportTuningSnapshot> LAST_TUNING = new AtomicReference<>();

    public static ImportTuningSnapshot lastTuningSnapshot() {
        return LAST_TUNING.get();
    }

    public void flush() {
        try {
            context.checkCancelled();
            throwIfFailed();
            flushBufferedBatch();
            if (workerPool != null) {
                awaitQuiesce();
            }
        } catch (RuntimeException | Error taskFailure) {
            recordFailure(taskFailure);
            throw taskFailure;
        }
    }

    private void flushBufferedBatch() {
        if (bufferedParameterRows.isEmpty() && bufferedConsumedRows == 0) {
            return;
        }
        PendingBatch batch = new PendingBatch(bufferedSqlTemplate, List.copyOf(bufferedParameterRows),
                List.copyOf(bufferedRowNumbers), submittedBatches, firstBufferedRow, bufferedConsumedRows);
        submittedBatches++;
        bufferedParameterRows.clear();
        bufferedRowNumbers.clear();
        bufferedConsumedRows = 0;
        bufferedChars = 0;
        bufferedSqlTemplate = null;
        executeBatch(batch);
    }

    private void executeBatch(PendingBatch batch) {
        if (workerPool != null) {
            submitBatch(batch);
        } else {
            executePendingBatch(batch);
        }
    }

    private void executePendingBatch(PendingBatch batch) {
        long started = System.nanoTime();
        int rows = batch.parameterRows().size();
        try {
            if (rows == 0) {
                reportBatchSuccess(batch, 0L);
                return;
            }
            long stored = ImportBatchTransactions.executeParameterizedBatch(retriesRejectedRows(),
                    Chat2DBContext.getConnection(), batch.sqlTemplate(), batch.parameterRows(), context,
                    this::checkActive);
            recordTuning(rows, System.nanoTime() - started);
            reportBatchSuccess(batch, stored);
        } catch (RuntimeException | Error batchFailure) {
            if (retriesRejectedRows() && !(batchFailure instanceof TaskCancelledException)) {
                int stored = retryRejectedRows(batch, batchFailure);
                recordTuning(rows, System.nanoTime() - started);
                reportPartialSuccess(batch, stored);
                return;
            }
            if (!(batchFailure instanceof TaskCancelledException)) {
                context.logError("IMPORT_BATCH_FAILED", "Could not import batch", Map.of(
                        "statementCount", rows,
                        "firstRow", batch.firstRowNumber(),
                        "message", StringUtils.defaultString(batchFailure.getMessage())));
            }
            recordFailure(batchFailure);
            throw batchFailure;
        } finally {
            if (workerPool != null) {
                batchCompleted();
            }
        }
    }

    private boolean retriesRejectedRows() {
        return errors != null && errors.toleratesRowFailures();
    }

    private int retryRejectedRows(PendingBatch batch, Throwable batchFailure) {
        context.logWarn("IMPORT_BATCH_RETRY", "Retrying a rejected batch row by row",
                Map.of("statementCount", batch.parameterRows().size(),
                        "message", reason(batchFailure)));
        int stored = 0;
        for (int index = 0; index < batch.parameterRows().size(); index++) {
            checkActive();
            List<Object> row = batch.parameterRows().get(index);
            try {
                stored += (int) ImportBatchTransactions.executeParameterizedBatch(false,
                        Chat2DBContext.getConnection(), batch.sqlTemplate(), List.of(row), context,
                        this::checkActive);
            } catch (TaskCancelledException e) {
                throw e;
            } catch (RuntimeException | Error rowFailure) {
                Long rowNumber = index < batch.rowNumbers().size() ? batch.rowNumbers().get(index) : null;
                errors.recordRejectedRow(rowNumber == null ? -1L : rowNumber, row, reason(rowFailure));
            }
        }
        return stored;
    }

    private static String reason(Throwable failure) {
        return failure instanceof TaskExecutionException taskFailure
                ? StringUtils.defaultIfBlank(taskFailure.publicMessage(), taskFailure.getCode())
                : StringUtils.defaultString(failure.getMessage());
    }

    private void recordTuning(int rows, long elapsed) {
        if (gate != null) {
            gate.record(rows, elapsed);
        }
        batchSizer.record(rows, elapsed);
    }

    private synchronized void reportBatchSuccess(PendingBatch batch, long stored) {
        importedCount.add(stored);
        consumedRows.add(batch.consumedRows());
        reportCommit(batch, importedCount.sum(), batch.consumedRows(), stored);
    }

    private synchronized void reportPartialSuccess(PendingBatch batch, int stored) {
        importedCount.add(stored);
        consumedRows.add(batch.consumedRows());
        reportCommit(batch, importedCount.sum(), batch.consumedRows(), stored);
        context.logInfo("IMPORT_ROWS_SKIPPED", "Batch completed with rejected rows", Map.of(
                "batch", batch.seq() + 1,
                "statementCount", batch.parameterRows().size(),
                "importedRows", stored,
                "rejectedRows", batch.parameterRows().size() - stored));
    }

    private void reportCommit(PendingBatch batch, long imported, int consumedInBatch, long batchImported) {
        long processed = consumedRows.sum();
        if (checkpoints != null) {
            long committedPrefix = checkpointWatermark.onBatchCommitted(batch.seq(), consumedInBatch);
            if (committedPrefix >= 0L) {
                checkpoints.batchCommitted(committedPrefix);
            }
        }
        progressReporter.report(processed);
        context.logInfo("BATCH_EXECUTED", "SQL batch executed",
                Map.of("batch", batch.seq() + 1, "statementCount", batch.parameterRows().size(),
                        "batchImportedRows", batchImported, "importedRows", imported,
                        "processedRows", processed));
    }

    private static int machineThreadCeiling() {
        return Math.max(1, Runtime.getRuntime().availableProcessors());
    }

    private static int effectiveWorkerCount(ConnectInfo connectInfo, int maxWorkers) {
        if (StringUtils.isBlank(connectInfo.getUrl())) {
            return 1;
        }
        return Math.min(BASE_WORKERS, maxWorkers);
    }

    private void ensureWorkerCapacity() {
        AdaptiveConcurrencyGate liveGate = gate;
        if (liveGate == null || closing.get()) {
            return;
        }
        int target = liveGate.totalPermits();
        synchronized (workerGrowthLock) {
            if (closing.get()) {
                return;
            }
            while (workerCount < target) {
                int index = workerCount;
                queues.add(new ArrayBlockingQueue<>(QUEUE_CAPACITY));
                workerPool.execute(() -> runWorker(index));
                workerCount = index + 1;
            }
        }
    }

    private void submitBatch(PendingBatch batch) {
        throwIfFailed();
        ensureWorkerCapacity();
        int inFlight = inFlightBatches.incrementAndGet();
        peakInFlightBatches.accumulateAndGet(inFlight, Math::max);
        BlockingQueue<PendingBatch> queue = queues.get((int) (batch.seq() % workerCount));
        try {
            while (!queue.offer(batch, 200L, TimeUnit.MILLISECONDS)) {
                throwIfFailed();
                context.checkCancelled();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            inFlightBatches.decrementAndGet();
            throw new TaskExecutionException(TaskErrorCode.IMPORT_FAILED.name(), "Import was interrupted");
        }
    }

    private void batchCompleted() {
        if (inFlightBatches.decrementAndGet() == 0) {
            synchronized (quiesceMonitor) {
                quiesceMonitor.notifyAll();
            }
        }
    }

    private void awaitQuiesce() {
        synchronized (quiesceMonitor) {
            while (inFlightBatches.get() > 0) {
                checkActive();
                try {
                    quiesceMonitor.wait(50L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new TaskExecutionException(TaskErrorCode.IMPORT_FAILED.name(),
                            "Import was interrupted");
                }
            }
        }
        throwIfFailed();
    }

    private void runWorker(int workerIndex) {
        Thread.currentThread().setName("chat2db-import-" + context.taskId() + "-" + workerIndex);
        ConnectInfo isolated = null;
        try (var ignored = Chat2DBContext.bindStatementGuard(statementGuard)) {
            isolated = connectInfo.copy();
            Chat2DBContext.putContext(isolated);
            ContextUtils.setContext(requestContext);
            if (loggingContext != null) {
                MDC.setContextMap(loggingContext);
            }
            while (true) {
                PendingBatch batch = queues.get(workerIndex).take();
                if (batch == END_OF_QUEUE) {
                    return;
                }
                gate.awaitPermit(this::checkActive);
                try {
                    checkActive();
                    if (!batch.parameterRows().isEmpty() && isolated.getConnection() == null) {
                        ConnectionPool.createNewConnection(isolated);
                    }
                    executePendingBatch(batch);
                } finally {
                    gate.release();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            recordFailure(new TaskCancelledException());
        } catch (Throwable t) {
            recordFailure(t);
        } finally {
            try {
                if (isolated != null) {
                    try {
                        isolated.close();
                    } finally {
                        isolated.setConnection(null);
                    }
                }
            } finally {
                Chat2DBContext.removeContext();
                ContextUtils.removeContext();
                MDC.clear();
            }
        }
    }

    private void recordFailure(Throwable taskFailure) {
        boolean firstFailure = failure.compareAndSet(null, taskFailure);
        aborted.set(true);
        if (firstFailure) {
            context.cancelResources();
        }
        synchronized (quiesceMonitor) {
            quiesceMonitor.notifyAll();
        }
    }

    private void checkActive() {
        throwIfFailed();
        context.checkCancelled();
    }

    private void throwIfFailed() {
        if (aborted.get()) {
            Throwable cause = failure.get();
            throw cause instanceof RuntimeException runtime ? runtime
                    : new TaskExecutionException(TaskErrorCode.IMPORT_FAILED.name(),
                    "Import failed", cause);
        }
    }

    private static final PendingBatch END_OF_QUEUE =
            new PendingBatch(null, List.of(), List.of(), -1L, Long.MAX_VALUE, 0);

    private record PendingBatch(String sqlTemplate, List<List<Object>> parameterRows,
            List<Long> rowNumbers, long seq, long firstRowNumber, int consumedRows) {
    }

    public void abort(Throwable sourceFailure) {
        recordFailure(sourceFailure);
    }

    @Override
    public void close() {
        Throwable existingFailure = failure.get();
        try {
            if (existingFailure == null) {
                flush();
            }
        } finally {
            if (workerPool != null) {
                closing.set(true);
                if (aborted.get()) {
                    workerPool.shutdownNow();
                } else {
                    for (BlockingQueue<PendingBatch> queue : queues) {
                        queue.add(END_OF_QUEUE);
                    }
                    workerPool.shutdown();
                }
                boolean interrupted = Thread.interrupted();
                try {
                    while (!workerPool.isTerminated()) {
                        try {
                            workerPool.awaitTermination(200L, TimeUnit.MILLISECONDS);
                        } catch (InterruptedException e) {
                            interrupted = true;
                            recordFailure(new TaskCancelledException());
                            workerPool.shutdownNow();
                        }
                    }
                } finally {
                    if (interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
            totalImportNanos = System.nanoTime() - createdNanos;
            long importedRows = importedCount.sum();
            double seconds = totalImportNanos / 1_000_000_000.0D;
            long rowsPerSecond = seconds > 0 ? (long) (importedRows / seconds) : 0L;
            log.info("Import batcher finished: workers={}, batches={}, imported rows={}, "
                            + "in {}s -> {} rows/s, final batch size={}, "
                            + "final gate permits={}",
                    workerCount, submittedBatches, importedRows,
                    Math.round(seconds), rowsPerSecond,
                    batchSizer.batchSize(), gate == null ? 1 : gate.availablePermits());
            LAST_TUNING.set(new ImportTuningSnapshot(workerCount, submittedBatches, importedRows,
                    totalImportNanos, batchSizer.batchSize(),
                    gate == null ? 1 : gate.availablePermits(), peakInFlightBatches.get()));
        }
    }
}
