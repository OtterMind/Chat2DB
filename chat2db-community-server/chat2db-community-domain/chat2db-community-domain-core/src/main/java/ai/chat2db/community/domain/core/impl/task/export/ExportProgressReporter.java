package ai.chat2db.community.domain.core.impl.task.export;

import ai.chat2db.community.domain.api.model.task.TaskProgress;
import ai.chat2db.community.domain.api.model.task.TaskStage;
import ai.chat2db.community.domain.api.service.task.TaskExecutionContext;

import java.util.function.LongSupplier;

public final class ExportProgressReporter {

    private static final long REPORT_INTERVAL_ROWS = 1_000L;

    private static final long REPORT_INTERVAL_NANOS = 1_000_000_000L;

    private final TaskExecutionContext context;

    private final LongSupplier nanoTime;

    private final long startedNanos;

    private long processedRows;

    private long lastReportedRows = -1L;

    private long lastReportNanos;

    private boolean reported;

    private int lastProgress;

    private String stage = TaskStage.EXPORTING.name();

    public ExportProgressReporter(TaskExecutionContext context, int initialProgress) {
        this(context, initialProgress, System::nanoTime);
    }

    ExportProgressReporter(TaskExecutionContext context, int initialProgress, LongSupplier nanoTime) {
        this.context = context;
        this.lastProgress = Math.max(0, initialProgress);
        this.nanoTime = nanoTime;
        this.startedNanos = nanoTime.getAsLong();
    }

    public synchronized void stage(int progress, String stage, String message) {
        lastProgress = Math.max(lastProgress, progress);
        if (stage != null && !stage.isBlank()) {
            this.stage = stage;
        }
        context.reportProgress(lastProgress, stage, message);
    }

    public synchronized void addRows(long rows) {
        if (rows <= 0L) {
            return;
        }
        processedRows += rows;
        long now = nanoTime.getAsLong();
        if (reported
                && now - lastReportNanos < REPORT_INTERVAL_NANOS
                && processedRows - lastReportedRows < REPORT_INTERVAL_ROWS) {
            return;
        }
        report(now);
    }

    public synchronized void flush() {
        report(nanoTime.getAsLong());
    }

    public synchronized long processedRows() {
        return processedRows;
    }

    private void report(long now) {
        if (processedRows == lastReportedRows && reported) {
            return;
        }
        double elapsedSeconds = (now - startedNanos) / 1_000_000_000.0d;
        Double rowsPerSecond = elapsedSeconds >= 1.0d ? processedRows / elapsedSeconds : null;
        lastReportedRows = processedRows;
        lastReportNanos = now;
        reported = true;
        context.reportProgress(TaskProgress.builder()
                .progress(lastProgress)
                .stage(stage)
                .message("Exported " + processedRows + " rows")
                .processedRows(processedRows)
                .rowsPerSecond(rowsPerSecond)
                .build());
    }
}
