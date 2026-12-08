package ai.chat2db.community.domain.core.impl.task.imports;

import ai.chat2db.community.domain.api.model.task.TaskCancelledException;
import ai.chat2db.community.domain.api.model.task.TaskErrorCode;
import ai.chat2db.community.domain.api.model.task.TaskEventCode;
import ai.chat2db.community.domain.api.model.task.TaskExecutionException;
import ai.chat2db.community.domain.api.service.task.TaskExecutionContext;
import ai.chat2db.community.domain.core.impl.task.TaskEventThrottle;
import ai.chat2db.spi.DefaultSQLExecutor;
import ai.chat2db.community.tools.util.I18nUtils;
import ai.chat2db.spi.sql.Chat2DBContext;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

public final class ImportSqlExecutor {

    private final TaskExecutionContext context;

    private final ImportErrorRecorder errorRecorder;

    private final AtomicInteger batchSequence = new AtomicInteger();

    private final LongAdder importedCount = new LongAdder();

    private final TaskEventThrottle batchEventThrottle = new TaskEventThrottle();

    public ImportSqlExecutor(TaskExecutionContext context) {
        this(context, null);
    }

    public ImportSqlExecutor(TaskExecutionContext context, ImportErrorRecorder errorRecorder) {
        this.context = context;
        this.errorRecorder = errorRecorder;
    }

    public void executeBatch(List<String> sqls) {
        if (CollectionUtils.isEmpty(sqls)) {
            return;
        }
        int batch = batchSequence.incrementAndGet();
        List<String> inserts = new ArrayList<>();
        int statementCount = 0;
        try {
            for (String sql : sqls) {
                context.checkCancelled();
                if (StringUtils.isBlank(sql)) {
                    continue;
                }
                statementCount++;
                if (sql.trim().toUpperCase().startsWith("INSERT")) {
                    inserts.add(sql);
                    continue;
                }
                flushInserts(inserts);
                executeStatement(sql);
            }
            flushInserts(inserts);
            logBatchExecuted(batch, statementCount);
        } catch (TaskCancelledException | TaskExecutionException e) {
            throw e;
        } catch (Exception e) {
            throw importFailure(e);
        }
    }

    public void executeParameterizedBatch(String sqlTemplate, List<List<Object>> parameterRows) {
        executeParameterizedBatch(sqlTemplate, null, parameterRows);
    }

    public int executeParameterizedBatch(String sqlTemplate, List<Long> rowNumbers,
            List<List<Object>> parameterRows) {
        return executeParameterizedBatch(sqlTemplate, rowNumbers, parameterRows, null);
    }

    public int executeParameterizedBatch(String sqlTemplate, List<Long> rowNumbers,
            List<List<Object>> parameterRows, java.util.function.LongConsumer onCommitted) {
        if (StringUtils.isBlank(sqlTemplate) || CollectionUtils.isEmpty(parameterRows)) {
            return 0;
        }
        int batch = batchSequence.incrementAndGet();
        int statementCount = parameterRows.size();
        boolean retryRows = retriesRejectedRows();
        try {
            context.checkCancelled();
            long stored = ImportBatchTransactions.executeParameterizedBatch(retryRows, Chat2DBContext.getConnection(),
                    sqlTemplate, parameterRows, context, context::checkCancelled);
            importedCount.add(stored);
            commit(onCommitted, statementCount);
            logBatchExecuted(batch, statementCount, stored);
            return (int) stored;
        } catch (TaskCancelledException e) {
            throw e;
        } catch (TaskExecutionException e) {
            if (!retryRows) {
                recordRejectedBatch(rowNumbers, parameterRows, e);
                throw e;
            }
            return commitRetriedRows(batch, sqlTemplate, rowNumbers, parameterRows, e, onCommitted);
        } catch (Exception e) {
            TaskExecutionException failure = importFailure(e);
            if (!retryRows) {
                recordRejectedBatch(rowNumbers, parameterRows, failure);
                throw failure;
            }
            return commitRetriedRows(batch, sqlTemplate, rowNumbers, parameterRows, failure, onCommitted);
        }
    }

    private int commitRetriedRows(int batch, String sqlTemplate, List<Long> rowNumbers,
            List<List<Object>> parameterRows, Exception batchFailure,
            java.util.function.LongConsumer onCommitted) {
        int stored = retryRejectedRows(sqlTemplate, rowNumbers, parameterRows, batchFailure);
        importedCount.add(stored);
        commit(onCommitted, stored);
        logBatchExecuted(batch, parameterRows.size(), stored);
        return stored;
    }

    private static void commit(java.util.function.LongConsumer onCommitted, int stored) {
        if (onCommitted != null) {
            onCommitted.accept(stored);
        }
    }

    private boolean retriesRejectedRows() {
        return errorRecorder != null && errorRecorder.toleratesRowFailures();
    }

    private void recordRejectedBatch(List<Long> rowNumbers, List<List<Object>> parameterRows, Exception failure) {
        if (errorRecorder != null) {
            errorRecorder.recordRejectedBatch(rowNumbers, parameterRows, reason(failure));
        }
    }

    private int retryRejectedRows(String sqlTemplate, List<Long> rowNumbers, List<List<Object>> parameterRows,
            Exception batchFailure) {
        String batchReason = reason(batchFailure);
        context.logWarn(TaskEventCode.IMPORT_BATCH_RETRY.name(), "Retrying a rejected batch row by row",
                Map.of("statementCount", parameterRows.size(), "message", batchReason));
        int stored = 0;
        for (int index = 0; index < parameterRows.size(); index++) {
            context.checkCancelled();
            List<Object> row = parameterRows.get(index);
            try {
                stored += (int) ImportBatchTransactions.executeParameterizedBatch(false,
                        Chat2DBContext.getConnection(), sqlTemplate, List.of(row), context,
                        context::checkCancelled);
            } catch (TaskCancelledException e) {
                throw e;
            } catch (Exception rowFailure) {
                errorRecorder.recordRejectedRow(rowNumber(rowNumbers, index), row, reason(rowFailure));
            }
        }
        return stored;
    }

    private static long rowNumber(List<Long> rowNumbers, int index) {
        if (rowNumbers == null || index >= rowNumbers.size() || rowNumbers.get(index) == null) {
            return -1L;
        }
        return rowNumbers.get(index);
    }

    private static String reason(Exception failure) {
        TaskExecutionException mapped = failure instanceof TaskExecutionException taskFailure
                ? taskFailure : importFailure(failure);
        return StringUtils.defaultIfBlank(mapped.publicMessage(), mapped.getCode());
    }

    public void executeSql(String sql) {
        if (StringUtils.isBlank(sql)) {
            return;
        }
        int batch = batchSequence.incrementAndGet();
        try {
            context.checkCancelled();
            executeStatement(sql);
            logBatchExecuted(batch, 1);
        } catch (TaskCancelledException | TaskExecutionException e) {
            throw e;
        } catch (Exception e) {
            throw importFailure(e);
        }
    }

    private void logBatchExecuted(int batch, int statementCount) {
        if (!batchEventThrottle.tryAcquire(TaskEventCode.BATCH_EXECUTED.name())) {
            return;
        }
        context.logInfo(TaskEventCode.BATCH_EXECUTED.name(), "SQL batch executed",
                Map.of("batch", batch, "statementCount", statementCount));
    }

    private void logBatchExecuted(int batch, int statementCount, long stored) {
        if (!batchEventThrottle.tryAcquire(TaskEventCode.BATCH_EXECUTED.name())) {
            return;
        }
        context.logInfo(TaskEventCode.BATCH_EXECUTED.name(), "SQL batch executed",
                Map.of("batch", batch, "statementCount", statementCount,
                        "batchImportedRows", stored, "importedRows", importedCount.sum()));
    }

    static TaskExecutionException importFailure(Exception error) {
        SQLException firstSqlError = null;
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sqlException) {
                String code = errorCode(sqlException);
                if (!"import.sql.executionFailed".equals(code)) {
                    return failure(code, sqlException, error);
                }
                if (firstSqlError == null) {
                    firstSqlError = sqlException;
                }
            }
        }
        return firstSqlError == null
                ? new TaskExecutionException(TaskErrorCode.IMPORT_FAILED.name(),
                        I18nUtils.getMessage("import.sql.executionFailed"), error)
                : failure("import.sql.executionFailed", firstSqlError, error);
    }

    private static TaskExecutionException failure(String code, SQLException sqlException, Exception error) {
        return new TaskExecutionException(TaskErrorCode.IMPORT_FAILED.name(), I18nUtils.getMessage(code),
                "SQLState=" + StringUtils.defaultString(sqlException.getSQLState())
                        + ", code=" + sqlException.getErrorCode(), error);
    }

    private static String errorCode(SQLException sqlException) {
        String state = StringUtils.defaultString(sqlException.getSQLState());
        if (state.startsWith("23")) return "import.sql.constraintViolation";
        if (state.startsWith("22")) return "import.sql.invalidValue";
        if (state.startsWith("42")) return "import.sql.invalidStatement";
        if (state.startsWith("08")) return "import.sql.connectionFailed";
        return "import.sql.executionFailed";
    }

    private void flushInserts(List<String> inserts) {
        if (inserts.isEmpty()) {
            return;
        }
        context.checkCancelled();
        DefaultSQLExecutor.getInstance().executeJdbcBatchInsert(
                Chat2DBContext.getConnection(), List.copyOf(inserts), context, context::checkCancelled);
        inserts.clear();
    }

    private void executeStatement(String sql) throws SQLException {
        context.checkCancelled();
        DefaultSQLExecutor.getInstance().execute(
                Chat2DBContext.getConnection(), sql, context, context::checkCancelled);
        context.checkCancelled();
    }
}
