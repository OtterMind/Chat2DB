package ai.chat2db.community.storage.imports;

import ai.chat2db.community.domain.api.model.file.StagedImportFile;
import ai.chat2db.community.domain.api.service.file.IImportFileStagingStore;
import ai.chat2db.community.domain.api.service.file.ImportStagingFiles;
import ai.chat2db.community.tools.util.ConfigUtils;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Slf4j
@Component
public class FileImportStagingStore implements IImportFileStagingStore {

    public static final String STORAGE_DIRECTORY_NAME = "storage";

    public static final String STAGING_DIRECTORY_NAME = "import-staging";

    public static final String LEGACY_DIRECTORY_NAME = "import-preview";

    static final String INDEX_FILE_PREFIX = "index-";

    static final String INDEX_FILE_SUFFIX = ".json";

    static final String TEMPORARY_FILE_PREFIX = ".import-staging-";

    static final String TEMPORARY_FILE_SUFFIX = ".tmp";

    private final long ownPid;

    private final ObjectMapper objectMapper;

    private final Path rootDirectory;

    private final Path legacyDirectory;

    private final long startedAt = System.currentTimeMillis();

    private final ReentrantLock indexLock = new ReentrantLock();

    @Autowired
    public FileImportStagingStore(ObjectMapper objectMapper) {
        this(objectMapper, defaultRootDirectory(), defaultLegacyDirectory());
    }

    public FileImportStagingStore(ObjectMapper objectMapper, Path rootDirectory, Path legacyDirectory) {
        this.objectMapper = objectMapper;
        this.rootDirectory = rootDirectory.toAbsolutePath().normalize();
        this.legacyDirectory = legacyDirectory.toAbsolutePath().normalize();
        this.ownPid = ProcessHandle.current().pid();
    }

    public static Path defaultRootDirectory() {
        return Path.of(ConfigUtils.getEnvBasePath(), STORAGE_DIRECTORY_NAME, STAGING_DIRECTORY_NAME);
    }

    public static Path defaultLegacyDirectory() {
        return Path.of(ConfigUtils.getBasePath(), LEGACY_DIRECTORY_NAME);
    }

    @PostConstruct
    public void prepareRootDirectory() {
        try {
            Files.createDirectories(rootDirectory);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to create import staging directory: " + rootDirectory, e);
        }
        deleteTemporaryFiles();
        cleanupPreviousRun();
    }

    @Override
    public String store(Path source, String extension) throws IOException {
        if (!ImportStagingFiles.isAllowedExtension(extension)) {
            throw new IllegalArgumentException("Unsupported import upload extension: " + extension);
        }
        Files.createDirectories(rootDirectory);
        String fileId = UUID.randomUUID().toString();
        Path target = resolveStagedFile(fileId, extension);
        Path temporary = Files.createTempFile(rootDirectory, TEMPORARY_FILE_PREFIX, TEMPORARY_FILE_SUFFIX);
        try {
            Files.copy(source, temporary, StandardCopyOption.REPLACE_EXISTING);
            moveFile(temporary, target);
        } finally {
            deleteTemporaryFile(temporary);
        }
        return fileId;
    }

    @Override
    public Optional<StagedImportFile> find(String fileId) {
        if (!ImportStagingFiles.isFileId(fileId)) {
            return Optional.empty();
        }
        return readStagedFiles().stream().filter(file -> file.fileId().equals(fileId)).findFirst();
    }

    @Override
    public List<StagedImportFile> list() {
        return readStagedFiles();
    }

    @Override
    public Optional<StagedImportFile> delete(String fileId) {
        if (!ImportStagingFiles.isFileId(fileId)) {
            return Optional.empty();
        }
        Optional<StagedImportFile> stored = find(fileId);
        try {
            if (stored.isPresent()) {
                Files.deleteIfExists(stored.get().path());
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to delete the staged import file " + fileId, e);
        }
        forgetClaim(fileId);
        return stored;
    }

    @Override
    public boolean saveClaim(String fileId, Instant claimedAt) {
        if (!ImportStagingFiles.isFileId(fileId) || claimedAt == null) {
            return false;
        }
        indexLock.lock();
        try {
            Map<String, Long> claims = new TreeMap<>(readOwnIndexClaims());
            claims.put(fileId, claimedAt.toEpochMilli());
            return writeOwnIndex(claims);
        } finally {
            indexLock.unlock();
        }
    }

    @Override
    public Map<String, Instant> claims() {
        indexLock.lock();
        try {
            Map<String, Instant> claims = new HashMap<>();
            for (Path indexFile : listIndexFiles()) {
                if (!isOwnIndexFile(indexFile) && !hasLiveOwner(indexFile)) {
                    continue;
                }
                readIndex(indexFile).ifPresent(index -> index.claims()
                        .forEach((fileId, claimedAt) -> claims.merge(fileId, Instant.ofEpochMilli(claimedAt),
                                (first, second) -> first.isAfter(second) ? first : second)));
            }
            return claims;
        } finally {
            indexLock.unlock();
        }
    }

    @Override
    public int migrateLegacyFiles() {
        if (sameDirectory(legacyDirectory, rootDirectory) || !Files.isDirectory(legacyDirectory)) {
            return 0;
        }
        List<Path> legacyFiles = legacyStagingFiles();
        if (legacyFiles.isEmpty()) {
            return 0;
        }
        try {
            Files.createDirectories(rootDirectory);
        } catch (IOException e) {
            log.warn("Keeping {} legacy import staging file(s) in {}: the staging directory is not writable",
                    legacyFiles.size(), legacyDirectory, e);
            return 0;
        }
        int moved = 0;
        for (Path file : legacyFiles) {
            Path target = rootDirectory.resolve(file.getFileName().toString());
            if (Files.exists(target)) {
                log.warn("Keeping the legacy import staging file {} in {}: {} already exists", file,
                        legacyDirectory, target);
                continue;
            }
            try {
                moveFile(file, target);
                moved++;
                log.info("Moved the legacy import staging file {} to {}", file, target);
            } catch (IOException e) {
                log.warn("Failed to move the legacy import staging file {}, keeping it in {}", file, legacyDirectory,
                        e);
            }
        }
        log.info("Moved {} of {} legacy import staging file(s) into {}", moved, legacyFiles.size(), rootDirectory);
        return moved;
    }

    void cleanupPreviousRun() {
        if (!Files.isDirectory(rootDirectory)) {
            return;
        }
        for (Path indexFile : listIndexFiles()) {
            if (isOwnIndexFile(indexFile) || hasLiveOwner(indexFile)) {
                continue;
            }
            int adopted = readIndex(indexFile).map(index -> index.claims().size()).orElse(0);
            if (!deleteIndexFile(indexFile)) {
                continue;
            }
            log.info("Released {} claim(s) of the process {} that is gone and removed its index {}", adopted,
                    pidOf(indexFile), indexFile);
        }
        indexLock.lock();
        try {
            writeOwnIndex(Map.of());
        } finally {
            indexLock.unlock();
        }
    }

    private List<StagedImportFile> readStagedFiles() {
        if (!Files.isDirectory(rootDirectory)) {
            return List.of();
        }
        Map<String, Instant> claims = claims();
        List<StagedImportFile> stored = new ArrayList<>();
        try (Stream<Path> entries = Files.list(rootDirectory)) {
            entries.map(entry -> readStagedFile(entry, claims)).flatMap(Optional::stream).forEach(stored::add);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read the import staging directory " + rootDirectory, e);
        }
        stored.sort(Comparator.comparing(StagedImportFile::lastModified).thenComparing(StagedImportFile::fileId));
        return stored;
    }

    private Optional<StagedImportFile> readStagedFile(Path entry, Map<String, Instant> claims) {
        Path fileName = entry.getFileName();
        if (fileName == null || !ImportStagingFiles.isStagedFileName(fileName.toString())) {
            return Optional.empty();
        }
        try {
            if (!Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS) || !Files.isReadable(entry)) {
                return Optional.empty();
            }
            Path file = entry.toRealPath(LinkOption.NOFOLLOW_LINKS);
            if (!belongsToRoot(file)) {
                return Optional.empty();
            }
            String name = fileName.toString();
            String fileId = ImportStagingFiles.fileIdOf(name);
            return Optional.of(new StagedImportFile(fileId, file, ImportStagingFiles.extensionOf(name),
                    Files.size(file), Files.getLastModifiedTime(file).toInstant(), claims.get(fileId)));
        } catch (IOException e) {
            log.warn("Skipping the unreadable import staging entry {}", entry, e);
            return Optional.empty();
        }
    }

    private boolean belongsToRoot(Path file) throws IOException {
        if (!Files.isDirectory(rootDirectory)) {
            return false;
        }
        Path directory = rootDirectory.toRealPath();
        Path parent = file.getParent();
        return parent != null && (parent.equals(directory) || Files.isSameFile(parent, directory));
    }

    private void forgetClaim(String fileId) {
        indexLock.lock();
        try {
            Map<String, Long> claims = new TreeMap<>(readOwnIndexClaims());
            if (claims.remove(fileId) != null) {
                writeOwnIndex(claims);
            }
        } finally {
            indexLock.unlock();
        }
    }

    private Path ownIndexFile() {
        return rootDirectory.resolve(INDEX_FILE_PREFIX + ownPid + INDEX_FILE_SUFFIX);
    }

    private boolean isOwnIndexFile(Path indexFile) {
        return indexFile.getFileName().toString().equals(ownIndexFile().getFileName().toString());
    }

    private List<Path> listIndexFiles() {
        if (!Files.isDirectory(rootDirectory)) {
            return List.of();
        }
        try (Stream<Path> entries = Files.list(rootDirectory)) {
            return entries.filter(Files::isRegularFile)
                    .filter(path -> isIndexFileName(path.getFileName().toString())).sorted()
                    .collect(Collectors.toList());
        } catch (IOException e) {
            log.warn("Failed to scan the import staging indexes in {}", rootDirectory, e);
            return List.of();
        }
    }

    static boolean isIndexFileName(String fileName) {
        return fileName.startsWith(INDEX_FILE_PREFIX) && fileName.endsWith(INDEX_FILE_SUFFIX);
    }

    private boolean hasLiveOwner(Path indexFile) {
        long pid = pidOf(indexFile);
        return pid > 0 && ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    private long pidOf(Path indexFile) {
        String name = indexFile.getFileName().toString();
        String pid = name.substring(INDEX_FILE_PREFIX.length(), name.length() - INDEX_FILE_SUFFIX.length());
        try {
            return Long.parseLong(pid);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private Map<String, Long> readOwnIndexClaims() {
        return readIndex(ownIndexFile()).map(ProcessIndex::claims).orElseGet(Map::of);
    }

    private Optional<ProcessIndex> readIndex(Path indexFile) {
        try {
            String content = Files.readString(indexFile, StandardCharsets.UTF_8).trim();
            if (content.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(objectMapper.readValue(content, ProcessIndex.class));
        } catch (IOException | RuntimeException e) {
            log.warn("Treating the unreadable import staging index {} as the index of a process that is gone",
                    indexFile, e);
            return Optional.empty();
        }
    }

    private boolean writeOwnIndex(Map<String, Long> claims) {
        Path indexFile = ownIndexFile();
        try {
            writeAtomically(indexFile,
                    objectMapper.writeValueAsBytes(new ProcessIndex(ownPid, startedAt, claims)));
            return true;
        } catch (JsonProcessingException e) {
            log.warn("Failed to serialise the import staging index {}", indexFile, e);
            return false;
        } catch (IOException e) {
            log.warn("Failed to update the import staging index {}", indexFile, e);
            return false;
        }
    }

    private void writeAtomically(Path target, byte[] content) throws IOException {
        Path temporary = target.resolveSibling("." + target.getFileName() + "." + UUID.randomUUID()
                + TEMPORARY_FILE_SUFFIX);
        try {
            Files.write(temporary, content, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            moveFileReplacing(temporary, target);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private boolean deleteIndexFile(Path indexFile) {
        try {
            Files.deleteIfExists(indexFile);
            return true;
        } catch (IOException e) {
            log.warn("Failed to delete the stale import staging index {}", indexFile, e);
            return false;
        }
    }

    private void moveFile(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target);
        }
    }

    private void moveFileReplacing(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    Path resolveStagedFile(String fileId, String extension) {
        if (!ImportStagingFiles.isFileId(fileId) || !ImportStagingFiles.isAllowedExtension(extension)) {
            throw new IllegalArgumentException("Unsupported import staging file name: " + fileId + "." + extension);
        }
        Path file = rootDirectory.resolve(ImportStagingFiles.fileName(fileId, extension)).normalize();
        if (!rootDirectory.equals(file.getParent())) {
            throw new IllegalArgumentException("Import staging file name leaves its directory: " + fileId);
        }
        return file;
    }

    private List<Path> legacyStagingFiles() {
        try (Stream<Path> tree = Files.walk(legacyDirectory)) {
            return tree.filter(Files::isRegularFile)
                    .filter(path -> {
                        Path fileName = path.getFileName();
                        return fileName != null && ImportStagingFiles.isStagedFileName(fileName.toString());
                    })
                    .sorted()
                    .collect(Collectors.toList());
        } catch (IOException e) {
            log.warn("Failed to list the legacy import staging files in {}", legacyDirectory, e);
            return List.of();
        }
    }

    private void deleteTemporaryFiles() {
        if (!Files.isDirectory(rootDirectory)) {
            return;
        }
        try (Stream<Path> entries = Files.list(rootDirectory)) {
            entries.filter(this::isUploadTemporaryFile).forEach(this::deleteTemporaryFile);
        } catch (IOException e) {
            log.warn("Failed to sweep the temporary import staging files in {}", rootDirectory, e);
        }
    }

    private boolean isUploadTemporaryFile(Path path) {
        Path fileName = path.getFileName();
        if (fileName == null) {
            return false;
        }
        String name = fileName.toString();
        return name.startsWith(TEMPORARY_FILE_PREFIX) && name.endsWith(TEMPORARY_FILE_SUFFIX)
                && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS);
    }

    private void deleteTemporaryFile(Path temporary) {
        if (temporary == null) {
            return;
        }
        try {
            Files.deleteIfExists(temporary);
        } catch (IOException e) {
            log.warn("Failed to clean up the temporary import staging file {}", temporary, e);
        }
    }

    private boolean sameDirectory(Path first, Path second) {
        return first.toAbsolutePath().normalize().equals(second.toAbsolutePath().normalize());
    }

    record ProcessIndex(long pid, long startedAt, Map<String, Long> claims) {

        ProcessIndex {
            claims = claims == null ? Map.of() : Map.copyOf(claims);
        }
    }
}
