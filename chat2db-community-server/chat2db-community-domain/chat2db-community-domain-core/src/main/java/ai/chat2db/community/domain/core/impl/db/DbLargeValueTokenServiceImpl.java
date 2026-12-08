package ai.chat2db.community.domain.core.impl.db;

import ai.chat2db.community.domain.api.model.db.LargeValueToken;
import ai.chat2db.community.domain.api.model.result.snapshot.ResultCursorHold;
import ai.chat2db.community.domain.api.model.result.snapshot.ResultSnapshotCell;
import ai.chat2db.community.domain.api.service.result.IResultSnapshotStore;
import ai.chat2db.community.domain.api.model.result.Header;
import ai.chat2db.community.domain.api.model.result.ResultCell;
import ai.chat2db.community.domain.api.model.request.db.DbLargeValueTokensAttachRequest;
import ai.chat2db.community.domain.api.service.db.IDbLargeValueTokenService;
import ai.chat2db.community.tools.exception.BusinessException;
import ai.chat2db.spi.sql.ResultCursorLeaseRegistry;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Service
public class DbLargeValueTokenServiceImpl implements IDbLargeValueTokenService {

    private static final Duration DEFAULT_TTL = Duration.ofMinutes(10);
    private static final long MAX_CAPTURED_CELL_BYTES = 256L * 1024 * 1024;

    private static final long LEASE_MIN_BYTES = 1024 * 1024L;

    private static final String TOO_LARGE_REASON_KEY = "largeCellValue.unsupportedTooLarge";

    private static final String UNSTORED_REASON_KEY = "largeCellValue.unsupportedUnstored";

    private static final String NO_SNAPSHOT_REASON_KEY = "largeCellValue.unsupportedNoSnapshot";

    private final Map<String, LargeValueToken> tokenCache = new ConcurrentHashMap<>();

    private final ObjectProvider<IResultSnapshotStore> snapshotStoreProvider;

    public DbLargeValueTokenServiceImpl() {
        this(null);
    }

    @Autowired
    public DbLargeValueTokenServiceImpl(ObjectProvider<IResultSnapshotStore> snapshotStoreProvider) {
        this.snapshotStoreProvider = snapshotStoreProvider;
    }

    private IResultSnapshotStore snapshotStore() {
        return snapshotStoreProvider == null ? null : snapshotStoreProvider.getIfAvailable();
    }

    @Override
    public void attachTokens(DbLargeValueTokensAttachRequest attachLargeValueTokensRequest) {
        String tableName = attachLargeValueTokensRequest == null ? null : attachLargeValueTokensRequest.getTableName();
        List<Header> headers = attachLargeValueTokensRequest == null ? null : attachLargeValueTokensRequest.getHeaders();
        List<List<ResultCell>> dataList = attachLargeValueTokensRequest == null ? null : attachLargeValueTokensRequest.getDataList();
        if (CollectionUtils.isEmpty(headers) || CollectionUtils.isEmpty(dataList)) {
            return;
        }
        cleanupExpired();
        String snapshotId = attachLargeValueTokensRequest.getSnapshotId();
        IResultSnapshotStore snapshotStore = snapshotId == null ? null : snapshotStore();
        if (snapshotStore != null && snapshotId != null) {
            attachSnapshotTokens(snapshotStore, attachLargeValueTokensRequest, snapshotId, headers, dataList);
            return;
        }
        int unresolved = 0;
        for (List<ResultCell> row : dataList) {
            if (row == null) {
                continue;
            }
            for (ResultCell cell : row) {
                if (cell != null && cell.isLargeValue()) {
                    cell.setUnsupportedReason(NO_SNAPSHOT_REASON_KEY);
                    unresolved++;
                }
            }
        }
        if (unresolved > 0) {
            log.error("Result snapshot is unavailable, {} large value(s) cannot be read: reason={} table={}",
                    unresolved, NO_SNAPSHOT_REASON_KEY, tableName);
        }
    }

    private void markUnsupported(ResultCell cell, String reasonKey, DbLargeValueTokensAttachRequest attachRequest,
                                 List<Header> headers, int row, int colIndex, String detail, RuntimeException cause) {
        cell.setUnsupportedReason(reasonKey);
        String message = String.format(
                "Large value cannot be read: reason=%s table=%s column=%s row=%d columnIndex=%d sizeBytes=%s "
                        + "valueType=%s (%s)",
                reasonKey, attachRequest.getTableName(), columnName(headers, colIndex), row, colIndex,
                cell.getSizeBytes(), cell.getValueType(), detail);
        if (cause == null) {
            log.warn(message);
        } else {
            log.warn(message, cause);
        }
    }

    private void attachSnapshotTokens(IResultSnapshotStore snapshotStore, DbLargeValueTokensAttachRequest attachRequest,
                                      String snapshotId, List<Header> headers, List<List<ResultCell>> dataList) {
        int rowOffset = attachRequest.getRowOffset();
        for (int rowIndex = 0; rowIndex < dataList.size(); rowIndex++) {
            List<ResultCell> row = dataList.get(rowIndex);
            if (row == null) {
                continue;
            }
            int absoluteRow = rowOffset + rowIndex;
            for (int colIndex = 0; colIndex < row.size() && colIndex < headers.size(); colIndex++) {
                ResultCell cell = row.get(colIndex);
                if (cell == null || !cell.isLargeValue()) {
                    continue;
                }
                if (cell.getRawValue() == null) {
                    markUnsupported(cell, UNSTORED_REASON_KEY, attachRequest, headers, absoluteRow, colIndex,
                            "the driver returned neither a value nor a handle", null);
                    continue;
                }
                if (cell.getSizeBytes() != null && cell.getSizeBytes() > MAX_CAPTURED_CELL_BYTES) {
                    markUnsupported(cell, TOO_LARGE_REASON_KEY, attachRequest, headers, absoluteRow, colIndex,
                            "above the per cell limit of " + MAX_CAPTURED_CELL_BYTES + " bytes", null);
                    continue;
                }
                int absoluteColumn = colIndex;
                ResultSnapshotCell captured;
                try {
                    captured = captureOrLease(snapshotStore, snapshotId, absoluteRow, absoluteColumn, cell);
                } catch (RuntimeException e) {
                    markUnsupported(cell, UNSTORED_REASON_KEY, attachRequest, headers, absoluteRow, absoluteColumn,
                            "storing the value failed", e);
                    continue;
                }
                cell.setSizeBytes(captured.getSizeBytes());
                cell.setSizeChars(captured.getSizeChars());
                LargeValueToken token = createToken(attachRequest.getTableName(), columnName(headers, colIndex), cell,
                        snapshotId, absoluteRow, absoluteColumn);
                tokenCache.put(token.getId(), token);
                cell.setLargeValueId(token.getId());
                cell.setRawValue(null);
            }
        }
    }

    private ResultSnapshotCell captureOrLease(IResultSnapshotStore snapshotStore, String snapshotId, int rowIndex,
                                              int columnIndex, ResultCell cell) {
        Object rawValue = cell.getRawValue();
        boolean handedOver = cell.carriesHandle();
        if (handedOver && cell.getSizeBytes() != null && cell.getSizeBytes() >= LEASE_MIN_BYTES) {
            ResultCursorHold hold = ResultCursorLeaseRegistry.holdForCurrentExecution();
            if (hold != null) {
                snapshotStore.addCursorHold(snapshotId, hold);
                return snapshotStore.lease(snapshotId, rowIndex, columnIndex, rawValue);
            }
        }
        return snapshotStore.capture(snapshotId, rowIndex, columnIndex, rawValue);
    }

    @Override
    public LargeValueToken requireValid(String id) {
        if (StringUtils.isBlank(id)) {
            throw new BusinessException("largeCellValue.tokenRequired");
        }
        LargeValueToken token = tokenCache.get(id);
        if (token == null) {
            throw new BusinessException("largeCellValue.tokenExpired");
        }
        if (Instant.now().isAfter(token.getExpiresAt())) {
            tokenCache.remove(id);
            if (token.getSnapshotId() != null) {
                releaseUnreferenced(Set.of(token.getSnapshotId()));
            }
            throw new BusinessException("largeCellValue.tokenExpired");
        }
        IResultSnapshotStore store = snapshotStore();
        if (store != null && token.getSnapshotId() != null && token.getRowIndex() != null
                && token.getColumnIndex() != null
                && !store.isCellAvailable(token.getSnapshotId(), token.getRowIndex(), token.getColumnIndex())) {
            tokenCache.remove(id);
            releaseUnreferenced(Set.of(token.getSnapshotId()));
            throw new BusinessException("largeCellValue.tokenExpired");
        }
        return token;
    }

    @Scheduled(fixedDelay = 60_000L)
    public void evictExpiredTokens() {
        cleanupExpired();
    }

    private void cleanupExpired() {
        Instant now = Instant.now();
        Set<String> releasedCandidates = new HashSet<>();
        tokenCache.entrySet().removeIf(entry -> {
            if (!now.isAfter(entry.getValue().getExpiresAt())) {
                return false;
            }
            if (entry.getValue().getSnapshotId() != null) {
                releasedCandidates.add(entry.getValue().getSnapshotId());
            }
            return true;
        });
        releaseUnreferenced(releasedCandidates);
    }

    @Override
    public void releaseUnusedFor(String snapshotId) {
        if (StringUtils.isBlank(snapshotId)) {
            return;
        }
        boolean stillReferenced = tokenCache.values().stream()
                .anyMatch(token -> snapshotId.equals(token.getSnapshotId()));
        if (stillReferenced) {
            return;
        }
        IResultSnapshotStore store = snapshotStore();
        if (store != null && store.isIdle(snapshotId)) {
            store.release(snapshotId);
        }
    }

    @Override
    public void releaseTokens(Collection<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return;
        }
        Set<String> candidates = new HashSet<>();
        for (String id : ids) {
            if (StringUtils.isBlank(id)) {
                continue;
            }
            LargeValueToken removed = tokenCache.remove(id);
            if (removed != null && removed.getSnapshotId() != null) {
                candidates.add(removed.getSnapshotId());
            }
        }
        releaseUnreferenced(candidates);
    }

    private void releaseUnreferenced(Set<String> candidates) {
        if (candidates.isEmpty()) {
            return;
        }
        Set<String> releasable = new HashSet<>(candidates);
        Set<String> stillReferenced = new HashSet<>();
        tokenCache.values().forEach(token -> {
            if (token.getSnapshotId() != null) {
                stillReferenced.add(token.getSnapshotId());
            }
        });
        releasable.removeAll(stillReferenced);
        if (releasable.isEmpty()) {
            return;
        }
        IResultSnapshotStore store = snapshotStore();
        if (store == null) {
            return;
        }
        releasable.stream().filter(store::isIdle).forEach(store::release);
    }


    private String columnName(List<Header> headers, int colIndex) {
        Header header = colIndex < headers.size() ? headers.get(colIndex) : null;
        return header == null ? null : StringUtils.defaultIfBlank(header.getColumnName(), header.getName());
    }

    private LargeValueToken createToken(String tableName, String columnName, ResultCell cell, String snapshotId,
                                        Integer rowIndex, Integer columnIndex) {
        return LargeValueToken.builder()
                .id(UUID.randomUUID().toString().replace("-", ""))
                .tableName(tableName)
                .columnName(columnName)
                .expiresAt(Instant.now().plus(DEFAULT_TTL))
                .valueType(cell.getValueType())
                .sqlType(cell.getSqlType())
                .columnType(cell.getColumnType())
                .snapshotId(snapshotId)
                .rowIndex(rowIndex)
                .columnIndex(columnIndex)
                .build();
    }


}
