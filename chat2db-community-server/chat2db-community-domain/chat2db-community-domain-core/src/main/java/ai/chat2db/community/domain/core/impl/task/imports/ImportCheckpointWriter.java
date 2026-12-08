package ai.chat2db.community.domain.core.impl.task.imports;

import ai.chat2db.community.domain.api.model.task.ImportTaskSpec;
import ai.chat2db.community.domain.api.model.task.TaskCancelledException;
import ai.chat2db.community.domain.api.model.task.TaskEventCode;
import ai.chat2db.community.domain.api.service.task.TaskExecutionContext;
import org.apache.commons.lang3.StringUtils;

import java.util.Map;

public final class ImportCheckpointWriter {

    private final TaskExecutionContext context;

    private final long resumeOffset;

    private final String targetTable;

    private final String conflictPolicy;

    private long processedRows;

    private long writtenRows;

    public ImportCheckpointWriter(TaskExecutionContext context, ImportTaskSpec spec) {
        if (context == null) {
            throw new IllegalArgumentException("A task context is required to checkpoint an import");
        }
        this.context = context;
        this.resumeOffset = ImportResumability.resumeOffset(spec);
        this.targetTable = spec.getTarget() == null ? null : spec.getTarget().getTableName();
        this.conflictPolicy = ImportResumability.duplicatePolicy(spec).name();
    }

    public synchronized void batchCommitted(long rowsProcessedInThisRun) {
        this.processedRows = resumeOffset + Math.max(0L, rowsProcessedInThisRun);
        write();
    }

    public synchronized void flush() {
        write();
    }

    public synchronized long processedRows() {
        return processedRows;
    }

    private void write() {
        if (processedRows <= writtenRows) {
            return;
        }
        writtenRows = processedRows;
        String checkpointJson = new ImportCheckpoint(processedRows, targetTable, conflictPolicy).toJson();
        try {
            context.saveCheckpoint(checkpointJson);
        } catch (TaskCancelledException cancelled) {
        } catch (RuntimeException | Error failure) {
            reportFailure(failure);
        }
    }

    private void reportFailure(Throwable failure) {
        try {
            context.logWarn(TaskEventCode.IMPORT_CHECKPOINT_FAILED.name(),
                    "Could not save the import checkpoint",
                    Map.of("processedRows", processedRows,
                            "message", StringUtils.defaultString(failure.getMessage())));
        } catch (RuntimeException | Error ignored) {
        }
    }
}
