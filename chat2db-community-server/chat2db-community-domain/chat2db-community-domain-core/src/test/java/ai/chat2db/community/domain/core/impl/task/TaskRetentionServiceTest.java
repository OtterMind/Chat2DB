package ai.chat2db.community.domain.core.impl.task;

import ai.chat2db.community.domain.api.model.PageResponse;
import ai.chat2db.community.domain.api.model.task.Task;
import ai.chat2db.community.domain.api.model.task.TaskEvent;
import ai.chat2db.community.domain.api.model.task.TaskProgress;
import ai.chat2db.community.domain.api.model.task.TaskQuery;
import ai.chat2db.community.domain.api.model.task.TaskStatus;
import ai.chat2db.community.domain.api.model.task.TaskStatusPatch;
import ai.chat2db.community.domain.api.model.task.TaskType;
import ai.chat2db.community.domain.api.service.file.IImportFileStagingService;
import ai.chat2db.community.domain.api.service.task.TaskStorage;
import com.alibaba.fastjson2.JSON;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TaskRetentionServiceTest {

    private static final long NOW = 1_000_000_000_000L;

    private static final long DAY = 24L * 60 * 60 * 1000;

    @Test
    void expiresTerminalTasksPastRetention() {
        Task expired = task(1L, TaskStatus.SUCCESS, NOW - 31 * DAY);
        Task recent = task(2L, TaskStatus.FAILED, NOW - 1 * DAY);

        assertEquals(List.of(1L), ids(TaskRetentionService.selectForDeletion(
                List.of(expired, recent), NOW, Duration.ofDays(30), 500, 0L)));
    }

    @Test
    void neverSelectsNonTerminalTasks() {
        Task running = task(1L, TaskStatus.RUNNING, NOW - 60 * DAY);
        Task pending = task(2L, TaskStatus.PENDING, NOW - 60 * DAY);

        assertTrue(TaskRetentionService.selectForDeletion(
                List.of(running, pending), NOW, Duration.ofDays(30), 1, 1L).isEmpty());
    }

    @Test
    void retentionCanBeDisabled() {
        Task expired = task(1L, TaskStatus.SUCCESS, NOW - 60 * DAY);

        assertTrue(TaskRetentionService.selectForDeletion(
                List.of(expired), NOW, Duration.ZERO, 0, 0L).isEmpty());
    }

    @Test
    void trimsOldestTerminalTasksBeyondTheCountLimit() {
        List<Task> tasks = List.of(
                task(1L, TaskStatus.SUCCESS, NOW - 5 * DAY),
                task(2L, TaskStatus.SUCCESS, NOW - 4 * DAY),
                task(3L, TaskStatus.SUCCESS, NOW - 3 * DAY),
                task(4L, TaskStatus.SUCCESS, NOW - 2 * DAY),
                task(5L, TaskStatus.SUCCESS, NOW - 1 * DAY));

        assertEquals(List.of(1L, 2L), ids(TaskRetentionService.selectForDeletion(
                tasks, NOW, Duration.ofDays(30), 3, 0L)));
    }

    @Test
    void trimsOldestTerminalTasksBeyondTheArtifactBudget(@TempDir Path directory) throws Exception {
        long size = 60L;
        Task oldest = withArtifact(task(1L, TaskStatus.SUCCESS, NOW - 3 * DAY), directory, "old.csv", size);
        Task newest = withArtifact(task(2L, TaskStatus.SUCCESS, NOW - 1 * DAY), directory, "new.csv", size);

        assertEquals(List.of(1L), ids(TaskRetentionService.selectForDeletion(
                List.of(newest, oldest), NOW, Duration.ofDays(30), 500, 100L)));
    }

    @Test
    void countsTheErrorArtifactTowardsTheBudget(@TempDir Path directory) throws Exception {
        Task task = withArtifact(task(1L, TaskStatus.SUCCESS, NOW - 1 * DAY), directory, "out.csv", 60L);
        Path error = directory.resolve("error.csv");
        Files.write(error, new byte[60]);
        task.setErrorArtifactId(error.toString());

        assertEquals(120L, TaskRetentionService.artifactBytes(task));
    }

    @Test
    void retentionProtectsUserExportDeliverablesInDownloadsAndExportPath(@TempDir Path directory) throws Exception {
        String previousHome = System.getProperty("user.home");
        Path fakeHome = Files.createDirectory(directory.resolve("home"));
        Path downloads = Files.createDirectory(fakeHome.resolve("Downloads"));
        Path customExportDir = Files.createDirectory(directory.resolve("custom-exports"));
        System.setProperty("user.home", fakeHome.toString());
        try {
            Path downloadedExport = Files.write(downloads.resolve("export.csv"), new byte[512]);
            Path customExport = Files.write(customExportDir.resolve("custom.csv"), new byte[512]);
            Path errorArtifact = Files.write(directory.resolve("error-rows.csv"), new byte[64]);
            Path stagedUpload = Files.write(directory.resolve("staged.csv"), new byte[32]);
            String fileId = java.util.UUID.randomUUID().toString();

            Task recentDownload = task(1L, TaskStatus.SUCCESS, NOW - 1000L);
            recentDownload.setType(TaskType.TABLE_DATA_EXPORT.name());
            recentDownload.setArtifactId(downloadedExport.toString());

            Task expiredCustomExport = task(2L, TaskStatus.SUCCESS, NOW - 31 * DAY);
            expiredCustomExport.setType(TaskType.TABLE_DATA_EXPORT.name());
            expiredCustomExport.setSpecJson(JSON.toJSONString(Map.of("exportPath", customExportDir.toString())));
            expiredCustomExport.setArtifactId(customExport.toString());

            Task expiredImport = task(3L, TaskStatus.FAILED, NOW - 31 * DAY);
            expiredImport.setType(TaskType.DATA_FILE_IMPORT.name());
            expiredImport.setErrorArtifactId(errorArtifact.toString());
            expiredImport.setSpecJson(JSON.toJSONString(Map.of("importFileId", fileId)));

            Map<Long, Task> storeMap = new LinkedHashMap<>();
            storeMap.put(1L, recentDownload);
            storeMap.put(2L, expiredCustomExport);
            storeMap.put(3L, expiredImport);
            List<String> released = new java.util.ArrayList<>();
            TaskStorage storage = new TaskStorage() {
                @Override
                public Task create(Task task, TaskEvent createdEvent) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public Optional<Task> get(Long taskId) {
                    return Optional.ofNullable(storeMap.get(taskId));
                }

                @Override
                public PageResponse<Task> list(TaskQuery query) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public boolean compareAndSetStatus(Long taskId, String expectedStatus, String targetStatus,
                        TaskStatusPatch patch, TaskEvent lifecycleEvent) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public boolean updateProgressIfRunning(Long taskId, TaskProgress progress) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public TaskEvent appendEvent(TaskEvent event) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public List<TaskEvent> listEvents(Long taskId, long afterSequence, int limit) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public List<TaskEvent> listEventsBefore(Long taskId, Long beforeSequence, int limit) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public List<Task> listNonTerminalTasks() {
                    return List.of();
                }

                @Override
                public List<Task> listTasksForRecovery() {
                    return List.copyOf(storeMap.values());
                }

                @Override
                public boolean deleteTerminalTask(Long taskId, Runnable commitAction) {
                    return storeMap.remove(taskId) != null;
                }
            };
            IImportFileStagingService staging = new IImportFileStagingService() {
                @Override
                public String stage(File file, String originalFileName) {
                    return null;
                }

                @Override
                public File resolve(String id) {
                    return stagedUpload.toFile();
                }

                @Override
                public void claimForTask(String id) {
                }

                @Override
                public void release(String id) {
                    released.add(id);
                    try {
                        Files.deleteIfExists(stagedUpload);
                    } catch (Exception ignored) {
                    }
                }
            };
            TaskDeletionServiceImpl deletions = new TaskDeletionServiceImpl(storage, new ArtifactServiceImpl(),
                    staging, directory.resolve("deletions.json").toFile());
            TaskRetentionService retention = new TaskRetentionService(storage, deletions, new ArtifactServiceImpl(),
                    Duration.ofDays(30), 500, 256L, Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC));

            retention.cleanupExpiredTasks();

            assertTrue(storage.get(1L).isPresent(),
                    "recent export in Downloads must not trigger over-budget deletion");
            assertTrue(Files.exists(downloadedExport), "Downloads export deliverable must remain on disk");
            assertTrue(storage.get(2L).isEmpty(), "expired export task metadata is still cleaned");
            assertTrue(Files.exists(customExport),
                    "expired export deliverable in exportPath must remain on disk");
            assertTrue(storage.get(3L).isEmpty(), "expired import task metadata is cleaned");
            assertFalse(Files.exists(errorArtifact), "internal error artifact must still be cleaned");
            assertFalse(Files.exists(stagedUpload), "unreferenced staged upload must still be cleaned");
            assertEquals(List.of(fileId), released);
        } finally {
            System.setProperty("user.home", previousHome);
        }
    }

    private static Task withArtifact(Task task, Path directory, String name, long size) throws Exception {
        Path file = directory.resolve(name);
        Files.write(file, new byte[(int) size]);
        task.setArtifactId(file.toString());
        return task;
    }

    private static Task task(long id, TaskStatus status, long finishedAtMillis) {
        return Task.builder()
                .id(id)
                .status(status.name())
                .createdAt(new Date(finishedAtMillis))
                .finishedAt(new Date(finishedAtMillis))
                .build();
    }

    private static List<Long> ids(List<Task> tasks) {
        return tasks.stream().map(Task::getId).toList();
    }
}
