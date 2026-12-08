package ai.chat2db.community.domain.core.impl.task.imports;

import java.util.HashMap;
import java.util.Map;

final class ImportCheckpointWatermark {

    private final Map<Long, Integer> waitingBatches = new HashMap<>();

    private long nextBatch;

    private long committedRows;

    long onBatchCommitted(long batchSequence, int rows) {
        if (batchSequence < nextBatch) {
            return -1L;
        }
        if (batchSequence > nextBatch) {
            waitingBatches.put(batchSequence, rows);
            return -1L;
        }
        committedRows += rows;
        nextBatch++;
        Integer waitingRows;
        while ((waitingRows = waitingBatches.remove(nextBatch)) != null) {
            committedRows += waitingRows;
            nextBatch++;
        }
        return committedRows;
    }

    long committedRows() {
        return committedRows;
    }
}
