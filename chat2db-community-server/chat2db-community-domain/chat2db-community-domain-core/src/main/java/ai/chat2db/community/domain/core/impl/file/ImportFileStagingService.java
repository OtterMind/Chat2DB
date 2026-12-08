package ai.chat2db.community.domain.core.impl.file;

import ai.chat2db.community.domain.api.model.file.StagedImportFile;
import ai.chat2db.community.domain.api.service.file.IImportFileStagingService;
import ai.chat2db.community.domain.api.service.file.IImportFileStagingStore;
import ai.chat2db.community.domain.api.service.file.ImportStagingFiles;
import ai.chat2db.community.tools.exception.BusinessException;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
@Slf4j
public class ImportFileStagingService implements IImportFileStagingService {

    static final Duration MAX_AGE = Duration.ofHours(24);

    static final Duration CLAIMED_MAX_AGE = Duration.ofDays(7);

    static final long MAX_SIZE_BYTES = 50L * 1024 * 1024;

    static final long DEFAULT_MAX_TOTAL_BYTES = 2L * 1024 * 1024 * 1024;

    private static final String ERROR_UNREADABLE = "import.preview.fileUnreadable";
    private static final String ERROR_TOO_LARGE = "import.preview.fileTooLarge";
    private static final String REASON_RELEASED = "released by the task";
    private static final String REASON_OVER_BUDGET = "over the staging budget";

    private final IImportFileStagingStore stagingStore;

    private final Duration maxAge;

    private final Duration claimedMaxAge;

    private final long maxTotalBytes;

    private final AtomicBoolean legacyMigrationDone = new AtomicBoolean();

    @Autowired
    public ImportFileStagingService(IImportFileStagingStore stagingStore,
            @Value("${chat2db.import.staging.max-total-bytes:2147483648}") long maxTotalBytes) {
        this(stagingStore, maxTotalBytes, MAX_AGE, CLAIMED_MAX_AGE);
    }

    ImportFileStagingService(IImportFileStagingStore stagingStore, long maxTotalBytes, Duration maxAge,
            Duration claimedMaxAge) {
        this.stagingStore = stagingStore;
        this.maxTotalBytes = maxTotalBytes;
        this.maxAge = maxAge;
        this.claimedMaxAge = claimedMaxAge;
    }

    @PostConstruct
    void prepareStagingOnStartup() {
        migrateLegacyFilesOnce();
        cleanupStagingFiles();
    }

    @Scheduled(fixedDelayString = "${chat2db.import.staging.cleanup-interval-ms:3600000}")
    public void cleanupStagingFiles() {
        try {
            deleteExpiredFiles();
            deleteFilesOverBudget();
        } catch (RuntimeException e) {
            log.warn("Failed to clean the import staging directory", e);
        }
    }

    @Override
    public String stage(File file, String originalFileName) {
        Path source = validateSource(file, originalFileName);
        migrateLegacyFilesOnce();
        cleanupStagingFiles();
        String extension = ImportStagingFiles.extensionOf(originalFileName);
        try {
            return stagingStore.store(source, extension);
        } catch (IOException e) {
            throw new BusinessException(ERROR_UNREADABLE, null, e);
        }
    }

    @Override
    public File resolve(String fileId) {
        if (!ImportStagingFiles.isFileId(fileId)) {
            throw new BusinessException(ERROR_UNREADABLE);
        }
        migrateLegacyFilesOnce();
        cleanupStagingFiles();
        try {
            return stagingStore.find(fileId)
                    .map(StagedImportFile::path)
                    .map(Path::toFile)
                    .orElseThrow(() -> new BusinessException(ERROR_UNREADABLE));
        } catch (UncheckedIOException e) {
            throw new BusinessException(ERROR_UNREADABLE, null, e);
        }
    }

    @Override
    public void claimForTask(String fileId) {
        if (!ImportStagingFiles.isFileId(fileId)) {
            throw new BusinessException(ERROR_UNREADABLE);
        }
        migrateLegacyFilesOnce();
        try {
            if (stagingStore.find(fileId).isEmpty()) {
                throw new BusinessException(ERROR_UNREADABLE);
            }
        } catch (UncheckedIOException e) {
            throw new BusinessException(ERROR_UNREADABLE, null, e);
        }
        if (!stagingStore.saveClaim(fileId, Instant.now())) {
            log.warn("The claim of the staged import file {} is not recorded in the process index", fileId);
        }
        cleanupStagingFiles();
    }

    @Override
    public void release(String fileId) {
        if (!ImportStagingFiles.isFileId(fileId)) {
            return;
        }
        try {
            stagingStore.delete(fileId).ifPresent(file -> logDeletion(file, REASON_RELEASED));
        } catch (RuntimeException e) {
            log.warn("Failed to delete the staged import file {} after the task completed", fileId, e);
        }
    }

    private void deleteExpiredFiles() {
        Instant now = Instant.now();
        Instant unclaimedDeadline = now.minus(maxAge);
        Instant claimedDeadline = now.minus(claimedMaxAge);
        for (StagedImportFile file : stagingStore.list()) {
            if (!file.lastModified().isBefore(unclaimedDeadline)) {
                continue;
            }
            Instant claimedAt = file.claimedAt();
            if (claimedAt == null) {
                deleteStagedFile(file, "unclaimed for more than " + lifetime(maxAge));
            } else if (claimedAt.isBefore(claimedDeadline)) {
                deleteStagedFile(file, "claimed more than " + lifetime(claimedMaxAge) + " ago");
            }
        }
    }

    private void deleteFilesOverBudget() {
        List<StagedImportFile> files = stagingStore.list();
        long total = files.stream().mapToLong(StagedImportFile::size).sum();
        if (total <= maxTotalBytes) {
            return;
        }
        Instant claimedDeadline = Instant.now().minus(claimedMaxAge);
        List<StagedImportFile> dropped = new ArrayList<>();
        long freed = 0L;
        for (StagedImportFile file : files) {
            if (total - freed <= maxTotalBytes) {
                break;
            }
            Instant claimedAt = file.claimedAt();
            if (claimedAt != null && !claimedAt.isBefore(claimedDeadline)) {
                continue;
            }
            if (deleteStagedFile(file, REASON_OVER_BUDGET)) {
                dropped.add(file);
                freed += file.size();
            }
        }
        if (!dropped.isEmpty()) {
            log.info("Dropped {} staged import file(s) over the {} byte budget, freeing {} byte(s): {}", dropped.size(),
                    maxTotalBytes, freed, dropped.stream().map(file -> file.path().getFileName().toString()).toList());
        }
    }

    private boolean deleteStagedFile(StagedImportFile file, String reason) {
        try {
            stagingStore.delete(file.fileId());
            logDeletion(file, reason);
            return true;
        } catch (RuntimeException e) {
            log.warn("Failed to delete the staged import file {} ({})", file.path(), reason, e);
            return false;
        }
    }

    private static String lifetime(Duration lifetime) {
        if (lifetime.toDays() > 0) {
            return lifetime.toDays() + " d";
        }
        if (lifetime.toHours() > 0) {
            return lifetime.toHours() + " h";
        }
        return lifetime.toMinutes() + " min";
    }

    private void logDeletion(StagedImportFile file, String reason) {
        log.info("Deleted the staged import file {} ({} byte(s), {})", file.path(), file.size(), reason);
    }

    private void migrateLegacyFilesOnce() {
        if (!legacyMigrationDone.compareAndSet(false, true)) {
            return;
        }
        try {
            int moved = stagingStore.migrateLegacyFiles();
            if (moved > 0) {
                log.info("Adopted {} legacy import staging file(s) into the workspace storage directory", moved);
            }
        } catch (RuntimeException e) {
            log.warn("Skipping the legacy import staging migration", e);
        }
    }

    private static Path validateSource(File file, String originalFileName) {
        if (file == null
                || !ImportStagingFiles.isAllowedExtension(ImportStagingFiles.extensionOf(originalFileName))) {
            throw new BusinessException(ERROR_UNREADABLE);
        }
        try {
            Path source = file.toPath().toRealPath(LinkOption.NOFOLLOW_LINKS);
            if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS) || !Files.isReadable(source)) {
                throw new BusinessException(ERROR_UNREADABLE);
            }
            if (Files.size(source) > MAX_SIZE_BYTES) {
                throw new BusinessException(ERROR_TOO_LARGE, new Object[]{MAX_SIZE_BYTES / (1024 * 1024)});
            }
            return source;
        } catch (IOException | InvalidPathException e) {
            throw new BusinessException(ERROR_UNREADABLE, null, e);
        }
    }
}
