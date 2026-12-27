package ai.chat2db.community.storage.large;

import ai.chat2db.community.domain.api.converter.LocalStorageConverter;
import ai.chat2db.community.domain.api.service.storage.IWorkspaceLocalStorage;
import ai.chat2db.community.storage.IdUtil;
import ai.chat2db.community.tools.util.ConfigUtils;
import cn.hutool.core.io.FileUtil;
import com.alibaba.fastjson2.JSON;
import com.google.common.collect.Lists;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.NavigableSet;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentSkipListMap;

@Slf4j
public class LargeDataStorage<T> implements IWorkspaceLocalStorage<T> {

    private static final String DB_STORAGE_PATH = ConfigUtils.getEnvBasePath()
            + File.separator + "storage";

    protected final ConcurrentSkipListMap<Long, T> dataMap = new ConcurrentSkipListMap<>();


    protected final String storageDir;

    protected final String filePath;

    private final int limit;
    private final Class<T> clazz;
    // An unreadable detail is not a deletion. Keep its ID when rewriting or restoring the index.
    private final NavigableSet<Long> unloadedIds = new TreeSet<>();

    protected LargeDataStorage(String name, Class<T> clazz, int limit) {
        this(name, clazz, limit, DB_STORAGE_PATH);
    }

    protected LargeDataStorage(String name, Class<T> clazz, int limit, String storageBasePath) {
        this(name, name, clazz, limit, storageBasePath);
    }

    protected LargeDataStorage(String storageDirectoryName, String indexName, Class<T> clazz, int limit) {
        this(storageDirectoryName, indexName, clazz, limit, DB_STORAGE_PATH);
    }

    protected LargeDataStorage(String storageDirectoryName, String indexName, Class<T> clazz, int limit,
            String storageBasePath) {
        this.storageDir = storageBasePath + File.separator + storageDirectoryName;
        this.filePath = storageDir + File.separator + indexName + ".json";
        this.limit = limit;
        this.clazz = clazz;
        if (!FileUtil.exist(filePath)) {
            FileUtil.writeUtf8String("", filePath);
        } else {
            FileUtil.readLines(filePath, "UTF-8").forEach(line -> {
                if (StringUtils.isNotBlank(line)) {
                    try {
                        Long id = Long.parseLong(line.trim());
                        loadDetail(id);
                    } catch (Exception e) {
                        log.error("LargeDataStorage error", e);
                    }
                }
            });
        }
    }

    protected String detailFilePath(Long id) {
        return storageDir + File.separator + id + ".json";
    }

    private void loadDetail(Long id) {
        if (dataMap.containsKey(id)) {
            return;
        }
        try {
            T detail = JSON.parseObject(Files.readString(Path.of(detailFilePath(id))), clazz);
            if (detail == null) {
                throw new IllegalStateException("Empty storage detail " + id);
            }
            dataMap.put(id, detail);
            unloadedIds.remove(id);
        } catch (IOException | RuntimeException failure) {
            unloadedIds.add(id);
            throw new IllegalStateException("Cannot load storage detail " + id, failure);
        }
    }

    @Override
    public synchronized List<T> getDataList() {
        return Lists.newArrayList(dataMap.values());
    }


    @Override
    public synchronized T getById(Long id) {
        if (id == null) {
            return null;
        }
        return dataMap.get(id);
    }

    @Override
    public synchronized Long save(T data) {
        if (data == null) {
            return null;
        }
        Long id = LocalStorageConverter.ensureId(data, this::generateId);
        upsertDataStrict(id, data);
        return id;
    }

    @Override
    public synchronized void update(T data) {
        Long id = LocalStorageConverter.getId(data);
        T before = getById(id);
        if (before != null) {
            // The merge mutates its first argument. Keep the published object intact until the write succeeds.
            T copy = JSON.parseObject(JSON.toJSONString(before), clazz);
            replaceData(id, getAfterSave(copy, data));
        }
    }

    @Override
    public synchronized void delete(Long id) {
        removeDataStrict(id);
    }

    public Long generateId() {
        return IdUtil.generateId();
    }

    protected synchronized void replaceData(Long id, T data) {
        if (id == null || data == null || !dataMap.containsKey(id)) {
            return;
        }
        try {
            saveDetailData(id, data);
        } catch (RuntimeException failure) {
            // A caller may have edited the same mutable instance returned by getById.
            try {
                String previous = Files.readString(Path.of(detailFilePath(id)));
                dataMap.put(id, JSON.parseObject(previous, clazz));
            } catch (IOException | RuntimeException restoreFailure) {
                failure.addSuppressed(restoreFailure);
            }
            throw failure;
        }
        dataMap.put(id, data);
    }

    protected synchronized void upsertDataStrict(Long id, T data) {
        if (id == null || data == null) {
            throw new IllegalArgumentException("id and data are required");
        }
        if (dataMap.containsKey(id)) {
            replaceData(id, data);
            return;
        }

        if (unloadedIds.contains(id)) {
            // The ID is already on disk, so no index write or eviction is needed.
            saveDetailData(id, data);
            unloadedIds.remove(id);
            dataMap.put(id, data);
            return;
        }
        Long evictedId = null;
        if (limit > 0 && dataMap.size() + unloadedIds.size() >= limit) {
            // Eviction needs the original detail for rollback. Retry before writing anything.
            if (!unloadedIds.isEmpty() && (dataMap.isEmpty() || unloadedIds.first() < dataMap.firstKey())) {
                loadDetail(unloadedIds.first());
            }
            evictedId = dataMap.firstKey();
        }
        saveDetailData(id, data);
        changeIndex(id, data, evictedId);
    }

    protected synchronized T removeDataStrict(Long id) {
        if (id != null && unloadedIds.contains(id)) {
            loadDetail(id);
        }
        if (id == null || !dataMap.containsKey(id)) {
            return null;
        }
        return changeIndex(null, null, id);
    }

    // Readers share the write lock so they cannot observe a tentative insert, eviction or delete.
    private T changeIndex(Long addedId, T added, Long removedId) {
        T removed = removedId == null ? null : dataMap.remove(removedId);
        if (addedId != null) {
            dataMap.put(addedId, added);
        }
        try {
            saveDataListOrThrow();
            if (removedId != null) {
                deleteDetailData(removedId);
            }
            return removed;
        } catch (RuntimeException failure) {
            if (addedId != null) {
                dataMap.remove(addedId);
            }
            if (removedId != null) {
                dataMap.put(removedId, removed);
                try {
                    if (Files.notExists(Path.of(detailFilePath(removedId)))) {
                        saveDetailData(removedId, removed);
                    }
                } catch (RuntimeException restoreFailure) {
                    failure.addSuppressed(restoreFailure);
                }
            }
            boolean indexRestored = restoreIndex(failure);
            if (indexRestored && addedId != null) {
                try {
                    deleteDetailData(addedId);
                } catch (RuntimeException cleanupFailure) {
                    if (cleanupFailure != failure) {
                        failure.addSuppressed(cleanupFailure);
                    }
                }
            }
            throw failure;
        }
    }

    private boolean restoreIndex(RuntimeException failure) {
        try {
            saveDataListOrThrow();
            return true;
        } catch (RuntimeException rollbackFailure) {
            if (rollbackFailure != failure) {
                failure.addSuppressed(rollbackFailure);
            }
            // A write can fail before or after the move. Never delete a detail still referenced on disk.
            try {
                return Files.readString(Path.of(filePath)).equals(indexContent());
            } catch (IOException | RuntimeException readFailure) {
                failure.addSuppressed(readFailure);
                return false;
            }
        }
    }

    protected void saveDetailData(Long id, T data) {
        if (data == null || id == null) {
            return;
        }
        try {
            writeUtf8Atomically(Path.of(detailFilePath(id)), JSON.toJSONString(data));
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to save storage detail " + id, e);
        }
    }

    protected void deleteDetailData(Long id) {
        if (id == null) {
            return;
        }
        try {
            Files.deleteIfExists(Path.of(detailFilePath(id)));
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to delete storage detail " + id, e);
        }
    }

    protected void saveDataList() {
        saveDataListOrThrow();
    }

    private String indexContent() {
        StringBuilder index = new StringBuilder();
        NavigableSet<Long> ids = dataMap.keySet();
        if (!unloadedIds.isEmpty()) {
            ids = new TreeSet<>(ids);
            ids.addAll(unloadedIds);
        }
        ids.forEach(id -> index.append(id).append('\n'));
        return index.toString();
    }

    protected void saveDataListOrThrow() {
        try {
            writeUtf8Atomically(Path.of(filePath), indexContent());
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to save storage index " + filePath, e);
        }
    }

    protected static void writeUtf8Atomically(Path target, String content) throws IOException {
        Path absoluteTarget = target.toAbsolutePath();
        Path directory = absoluteTarget.getParent();
        if (directory != null) {
            Files.createDirectories(directory);
        }
        Path temporary = absoluteTarget.resolveSibling(
                "." + absoluteTarget.getFileName() + "." + UUID.randomUUID() + ".tmp");
        try {
            byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            try {
                Files.move(temporary, absoluteTarget, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, absoluteTarget, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | RuntimeException failure) {
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException | RuntimeException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }
}
