package ai.chat2db.community.storage.snapshot;

import ai.chat2db.community.domain.api.model.result.snapshot.ResultSnapshot;
import ai.chat2db.community.domain.api.model.result.snapshot.ResultSnapshotCell;
import ai.chat2db.community.domain.api.model.result.snapshot.SnapshotReadChunk;
import ai.chat2db.community.tools.exception.BusinessException;

import java.sql.Blob;
import java.sql.Clob;
import java.sql.SQLException;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

class LeasedCellReader {

    private final Map<String, Map<Long, CursorTextReader>> textReaders = new ConcurrentHashMap<>();

    SnapshotReadChunk read(ResultSnapshot snapshot, ResultSnapshotCell cell, Object handle, long offset, int limit) {
        if (snapshot.hasExpiredCursorHold()) {
            expireSnapshot(snapshot, cell);
            throw new BusinessException("largeCellValue.snapshotExpired");
        }
        snapshot.touchCursorHolds();
        try {
            if (handle instanceof Blob blob) {
                byte[] binary = blobSlice(cell, blob, offset, limit);
                long nextOffset = offset + binary.length;
                snapshot.touchCursorHolds();
                return SnapshotReadChunk.builder()
                        .value(Base64.getEncoder().encodeToString(binary))
                        .offset(offset)
                        .nextOffset(nextOffset)
                        .eof(binary.length == 0 || nextOffset >= cell.getSizeBytes())
                        .sizeBytes(cell.getSizeBytes())
                        .sizeChars(null)
                        .build();
            }
            if (!(handle instanceof Clob clob)) {
                throw new BusinessException("largeCellValue.snapshotReadFailed", new Object[]{"leased value"});
            }
            CursorTextReader reader = textReaders
                    .computeIfAbsent(snapshot.getSnapshotId(), key -> new ConcurrentHashMap<>())
                    .computeIfAbsent(ResultSnapshot.cellKey(cell.getRowIndex(), cell.getColumnIndex()),
                            key -> new CursorTextReader(clob));
            CursorTextReader.SliceResult slice = reader.slice(offset, limit);
            if (slice.complete()) {
                cell.setSizeBytes(slice.knownSizeBytes());
            }
            long reportedSizeBytes = slice.complete()
                    ? slice.knownSizeBytes()
                    : Math.max(cell.getSizeBytes(), slice.knownSizeBytes());
            boolean eof = slice.complete() && slice.nextOffset() >= slice.knownSizeBytes();
            snapshot.touchCursorHolds();
            return SnapshotReadChunk.builder()
                    .value(Base64.getEncoder().encodeToString(slice.bytes()))
                    .offset(offset)
                    .nextOffset(slice.nextOffset())
                    .eof(eof)
                    .sizeBytes(reportedSizeBytes)
                    .sizeChars(cell.getSizeChars())
                    .build();
        } catch (BusinessException e) {
            if (snapshot.hasExpiredCursorHold()) {
                expireSnapshot(snapshot, cell);
                throw new BusinessException("largeCellValue.snapshotExpired", null, e);
            }
            throw e;
        }
    }

    void discard(String snapshotId) {
        textReaders.remove(snapshotId);
    }

    private void expireSnapshot(ResultSnapshot snapshot, ResultSnapshotCell cell) {
        discard(snapshot.getSnapshotId());
        cell.setMemoryValue(null);
    }

    private byte[] blobSlice(ResultSnapshotCell cell, Blob blob, long offset, int limit) {
        long size = cell.getSizeBytes();
        if (offset >= size) {
            return new byte[0];
        }
        int wanted = (int) Math.min(limit, size - offset);
        try {
            return blob.getBytes(offset + 1, wanted);
        } catch (SQLException e) {
            throw new BusinessException("largeCellValue.snapshotReadFailed", new Object[]{"leased value"}, e);
        }
    }
}
