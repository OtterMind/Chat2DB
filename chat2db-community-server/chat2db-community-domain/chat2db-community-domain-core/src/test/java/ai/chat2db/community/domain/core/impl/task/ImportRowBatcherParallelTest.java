package ai.chat2db.community.domain.core.impl.task;

import ai.chat2db.community.domain.api.config.DBConfig;
import ai.chat2db.community.domain.api.config.DriverConfig;
import ai.chat2db.community.domain.api.model.PageResponse;
import ai.chat2db.community.domain.api.model.task.ArtifactDraft;
import ai.chat2db.community.domain.api.model.task.ImportColumnMapping;
import ai.chat2db.community.domain.api.model.task.ImportTaskSpec;
import ai.chat2db.community.domain.api.model.task.Task;
import ai.chat2db.community.domain.api.model.task.TaskEvent;
import ai.chat2db.community.domain.api.model.task.TaskExecutionException;
import ai.chat2db.community.domain.api.model.task.TaskQuery;
import ai.chat2db.community.domain.api.model.task.TaskStatusPatch;
import ai.chat2db.community.domain.api.model.task.TaskTargetSnapshot;
import ai.chat2db.community.domain.api.service.task.TaskStorage;
import ai.chat2db.community.domain.api.model.task.TaskProgress;
import ai.chat2db.community.domain.core.impl.task.imports.excel.CSVImporter;
import ai.chat2db.community.domain.core.impl.task.imports.ImportCheckpoint;
import ai.chat2db.community.domain.core.impl.task.imports.ImportRowBatcher;
import ai.chat2db.community.domain.api.model.task.TaskStatus;
import ai.chat2db.community.tools.constant.JdbcDriverConstants;
import ai.chat2db.spi.DefaultMetaService;
import ai.chat2db.spi.IDbMetaData;
import ai.chat2db.spi.IPlugin;
import ai.chat2db.spi.model.datasource.ConnectInfo;
import ai.chat2db.spi.sql.Chat2DBContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import ai.chat2db.community.domain.api.service.task.TaskExecutionContext;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The parallel import path end to end: multiple workers, each on its own dedicated connection,
 * execute partitioned batches while the caller keeps producing. Verifies that parallel workers
 * insert every row exactly once and propagate failed batches without retrying their rows.
 */
class ImportRowBatcherParallelTest {

    private static final String DB_TYPE = "PARALLEL_IMPORT_TEST";

    private static final String H2_DRIVER_NAME = "parallel-import-test-h2.jar";

    private static String previousUserHome;

    @TempDir
    Path tempDirectory;

    private java.sql.Connection connection;
    private IPlugin previousPlugin;
    private InMemoryTaskStorage storage;

    @BeforeAll
    static void isolateHomeAndSeedDriver() throws Exception {
        // JdbcJarUtils resolves driver names against the driver library under user.home and
        // cannot load an absolute jar path, so seed a copy of the H2 jar and isolate the home
        // directory so worker connections can load the fixture driver.
        previousUserHome = System.getProperty("user.home");
        File tempHome = Files.createTempDirectory("chat2db-parallel-import-home").toFile();
        System.setProperty("user.home", tempHome.getAbsolutePath());
        File libDir = new File(JdbcDriverConstants.DRIVER_LIB_PATH);
        libDir.mkdirs();
        File h2Jar = new File(org.h2.Driver.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Files.copy(h2Jar.toPath(), new File(libDir, H2_DRIVER_NAME).toPath(),
                StandardCopyOption.REPLACE_EXISTING);
    }

    @AfterAll
    static void restoreHome() {
        System.setProperty("user.home", previousUserHome);
    }

    @BeforeEach
    void setUp() throws Exception {
        DBConfig config = new DBConfig();
        config.setDbType(DB_TYPE);
        config.setDefaultDriverConfig(new DriverConfig());
        previousPlugin = Chat2DBContext.PLUGIN_MAP.put(DB_TYPE, new IPlugin() {
            @Override
            public DBConfig getDBConfig() {
                return config;
            }

            @Override
            public IDbMetaData getDbMetaData() {
                return new DefaultMetaService();
            }
        });
        connection = DriverManager.getConnection("jdbc:h2:mem:parallel_import");
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE BULK_ROWS (ID INT PRIMARY KEY, NAME VARCHAR(50))");
        }
        ConnectInfo connectInfo = new ConnectInfo();
        connectInfo.setDbType(DB_TYPE);
        // A real URL plus driver config so parallel workers can build their own dedicated
        // connections through ConnectionPool, exactly like the production call path.
        connectInfo.setUrl("jdbc:h2:mem:parallel_import");
        connectInfo.setDriverConfig(h2DriverConfig());
        connectInfo.setConnection(connection);
        Chat2DBContext.putContext(connectInfo);
        storage = new InMemoryTaskStorage();
    }

    @AfterEach
    void tearDown() throws Exception {
        Chat2DBContext.removeContext();
        if (previousPlugin == null) {
            Chat2DBContext.PLUGIN_MAP.remove(DB_TYPE);
        } else {
            Chat2DBContext.PLUGIN_MAP.put(DB_TYPE, previousPlugin);
        }
        connection.close();
    }

    private static DriverConfig h2DriverConfig() {
        DriverConfig driverConfig = new DriverConfig();
        driverConfig.setJdbcDriver(H2_DRIVER_NAME);
        driverConfig.setJdbcDriverClass("org.h2.Driver");
        return driverConfig;
    }

    private TaskExecutionContextImpl contextFor(ImportTaskSpec spec) {
        Long taskId = storage.create(Task.builder().type("DATA_FILE_IMPORT").name("import")
                .target(spec.getTarget()).build(), TaskEvent.builder()
                .level("INFO").code("TASK_CREATED").message("created").build()).getId();
        return new TaskExecutionContextImpl(taskId, new RunningTask(taskId),
                storage, new ArtifactServiceImpl());
    }

    private ImportTaskSpec csvSpec(Path csv) {
        return ImportTaskSpec.builder()
                .taskType("DATA_FILE_IMPORT")
                .sourceFile(csv.toString())
                .importFileId("parallel-import-test-source")
                .format("CSV")
                .target(TaskTargetSnapshot.builder().dataSourceId(1L).tableName("BULK_ROWS").build())
                .mode("FAST")
                .columnMappings(List.of(
                        new ImportColumnMapping("ID", "ID"),
                        new ImportColumnMapping("NAME", "NAME")))
                .build();
    }

    private Path writeCsv(String... lines) throws Exception {
        Path csv = tempDirectory.resolve("bulk.csv");
        StringBuilder content = new StringBuilder("ID,NAME\n");
        for (String line : lines) {
            content.append(line).append('\n');
        }
        Files.writeString(csv, content.toString(), StandardCharsets.UTF_8);
        return csv;
    }

    private List<Integer> importedIds() throws Exception {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT ID FROM BULK_ROWS ORDER BY ID")) {
            List<Integer> ids = new ArrayList<>();
            while (rows.next()) {
                ids.add(rows.getInt(1));
            }
            return ids;
        }
    }

    @Test
    void parallelWorkersInsertEveryRowExactlyOnce() throws Exception {
        // Enough rows that even the contract baseline batch (20000 rows) splits into many batches,
        // so the assertion below observes real overlap instead of a single-batch edge case.
        int rows = 200_000;
        String[] lines = new String[rows];
        for (int index = 0; index < rows; index++) {
            lines[index] = (index + 1) + ",name-" + (index + 1);
        }
        Path csv = writeCsv(lines);
        ImportTaskSpec spec = csvSpec(csv);

        new CSVImporter().run(spec, contextFor(spec));

        List<Integer> ids = importedIds();
        assertEquals(rows, ids.size(), "parallel import must not lose or duplicate rows");
        assertEquals(1, ids.get(0));
        assertEquals(rows, ids.get(rows - 1));
        String checkpointJson = storage.get(1L).orElseThrow().getCheckpointJson();
        assertEquals(rows, ImportCheckpoint.fromJson(checkpointJson).processedRows(),
                "the final checkpoint must cover the whole contiguous prefix");
        ImportRowBatcher.ImportTuningSnapshot tuning = ImportRowBatcher.lastTuningSnapshot();
        assertTrue(tuning.batches() > 1, "the import must be split into several batches");
        assertTrue(tuning.peakInFlightBatches() > 1,
                "the producer must have more than one submitted batch in flight");
        assertTrue(tuning.gatePermits() <= Runtime.getRuntime().availableProcessors(),
                "the fan-out must never exceed the machine's available parallelism");
    }

    @Test
    void parallelImportUsesParsedRowsWithQuotedNewlines() throws Exception {
        ImportTaskSpec spec = csvSpec(writeCsv("1,\"Alice\nCooper\"", "2,Bob"));

        new CSVImporter().run(spec, contextFor(spec));

        assertEquals(List.of(1, 2), importedIds());
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT NAME FROM BULK_ROWS WHERE ID=1")) {
            assertTrue(rows.next());
            assertEquals("Alice\nCooper", rows.getString(1));
        }
        assertEquals(Math.min(4, Runtime.getRuntime().availableProcessors()),
                ImportRowBatcher.lastTuningSnapshot().workers());
    }

    @Test
    void excelFailsTheTaskAndKeepsTheAppliedBatchRowsEvenWithAFastModeField() throws Exception {
        Path workbook = tempDirectory.resolve("bulk.xlsx");
        com.alibaba.excel.EasyExcel.write(workbook.toFile())
                .head(List.of(List.of("ID"), List.of("NAME")))
                .sheet().doWrite(List.of(List.of(1, "Alice"), List.of(1, "duplicate"), List.of(2, "Bob")));
        ImportTaskSpec spec = csvSpec(workbook);
        spec.setFormat("XLSX");

        assertThrows(TaskExecutionException.class,
                () -> new ai.chat2db.community.domain.core.impl.task.imports.excel.XLSXImporter().run(spec, contextFor(spec)));

        assertEquals(List.of(1, 2), importedIds());
    }

    @Test
    void failedFinalBatchPropagatesWorkerFailureAndKeepsCommittedRows() throws Exception {
        ImportTaskSpec spec = csvSpec(writeCsv("1,ok", "1,duplicate", "2,ok"));
        TaskExecutionContextImpl context = contextFor(spec);

        assertThrows(TaskExecutionException.class, () -> new CSVImporter().run(spec, context));

        assertEquals(List.of(1, 2), importedIds(), "H2 commits successful statements in the failed JDBC batch");
        assertNull(context.artifactDraft());
        assertTrue(storage.events.stream().anyMatch(event -> "IMPORT_BATCH_FAILED".equals(event.getCode())));
        assertFalse(storage.events.stream().anyMatch(event -> "IMPORT_SUMMARY".equals(event.getCode())));
    }

    @Test
    void failedParallelBatchesReportFailureWithPartialWrites() throws Exception {
        String[] lines = new String[80_000];
        for (int index = 0; index < lines.length; index++) {
            // Every batch contains constraint violations, so the task must report failure.
            lines[index] = (index % 2) + ",ok";
        }
        ImportTaskSpec spec = csvSpec(writeCsv(lines));

        assertThrows(TaskExecutionException.class, () -> new CSVImporter().run(spec, contextFor(spec)));

        assertEquals(List.of(0, 1), importedIds());
        assertFalse(storage.events.stream().anyMatch(event -> "IMPORT_SUMMARY".equals(event.getCode())));
    }

    @Test
    void fastSkipErrorRowsRetriesTheRejectedBatchAndRecordsTheRejectedRows() throws Exception {
        String tooLong = "x".repeat(60);
        ImportTaskSpec spec = csvSpec(writeCsv("1,ok", "2," + tooLong, "3,fine"));
        spec.setFailurePolicy("SKIP_ERROR_ROWS");
        TaskExecutionContextImpl context = contextFor(spec);

        new CSVImporter().run(spec, context);

        assertEquals(List.of(1, 3), importedIds(),
                "the storable rows of the rejected batch are stored exactly once");
        ArtifactDraft errorDraft = context.errorArtifactDraft();
        assertNotNull(errorDraft, "the fast path must stage the rejected rows");
        String errorRows = Files.readString(errorDraft.getTemporaryFile().toPath(), StandardCharsets.UTF_8);
        assertTrue(errorRows.contains(tooLong), errorRows);
        assertTrue(storage.events.stream().anyMatch(event -> "IMPORT_ROWS_SKIPPED".equals(event.getCode())));
        assertEquals(3L, ImportCheckpoint.fromJson(storage.get(1L).orElseThrow().getCheckpointJson())
                        .processedRows(),
                "the checkpoint counts the rejected row too");
    }

    @Test
    void fastSkipPolicyCountsConversionRejectedRowsInCheckpointAndNeverDuplicatesOnResume() throws Exception {
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE NO_PK_ROWS (ID INT, NAME VARCHAR(30000))");
        }
        String bigName = "a".repeat(25_000);
        int totalValid = 180;
        String[] lines = new String[totalValid + 1];
        lines[0] = "1," + bigName;
        lines[1] = "bad_int," + bigName;
        for (int id = 2; id <= totalValid; id++) {
            lines[id] = id + "," + bigName;
        }
        Path csv = writeCsv(lines);

        ImportTaskSpec interrupted = csvSpec(csv);
        interrupted.getTarget().setTableName("NO_PK_ROWS");
        interrupted.setFailurePolicy("SKIP_ERROR_ROWS");
        TaskExecutionContextImpl delegate = contextFor(interrupted);
        java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean(false);
        TaskExecutionContext stopAfterFirstCheckpoint = new TaskExecutionContext() {
            @Override
            public Long taskId() {
                return delegate.taskId();
            }

            @Override
            public void reportProgress(int progress, String stage, String message) {
                delegate.reportProgress(progress, stage, message);
            }

            @Override
            public void logInfo(String code, String message) {
                delegate.logInfo(code, message);
            }

            @Override
            public void logInfo(String code, String message, Map<String, Object> details) {
                delegate.logInfo(code, message, details);
            }

            @Override
            public void logWarn(String code, String message, Map<String, Object> details) {
                delegate.logWarn(code, message, details);
            }

            @Override
            public void logError(String code, String message, Map<String, Object> details) {
                delegate.logError(code, message, details);
            }

            @Override
            public void checkCancelled() {
                if (cancelled.get()) {
                    throw new ai.chat2db.community.domain.api.model.task.TaskCancelledException();
                }
            }

            @Override
            public void registerCancelable(ai.chat2db.community.domain.api.service.task.TaskCancelable resource) {
                delegate.registerCancelable(resource);
            }

            @Override
            public void onStatementCreated(java.sql.Statement statement) {
                delegate.onStatementCreated(statement);
            }

            @Override
            public void onStatementClosed(java.sql.Statement statement) {
                delegate.onStatementClosed(statement);
            }

            @Override
            public ArtifactDraft createArtifact(String outputDirectory, String fileName, String mediaType) {
                return delegate.createArtifact(outputDirectory, fileName, mediaType);
            }

            @Override
            public ArtifactDraft createErrorArtifact(String outputDirectory, String fileName, String mediaType) {
                return delegate.createErrorArtifact(outputDirectory, fileName, mediaType);
            }

            @Override
            public void write(String content) {
                delegate.write(content);
            }

            @Override
            public void saveCheckpoint(String checkpointJson) {
                delegate.saveCheckpoint(checkpointJson);
                cancelled.set(true);
            }
        };

        assertThrows(ai.chat2db.community.domain.api.model.task.TaskCancelledException.class,
                () -> new CSVImporter().run(interrupted, stopAfterFirstCheckpoint));

        long checkpointRows = ImportCheckpoint.fromJson(storage.get(1L).orElseThrow().getCheckpointJson()).processedRows();
        assertTrue(checkpointRows > 0L && checkpointRows < totalValid + 1L,
                "expected partial progress before resume, got " + checkpointRows);

        ImportTaskSpec resumed = csvSpec(csv);
        resumed.getTarget().setTableName("NO_PK_ROWS");
        resumed.setFailurePolicy("SKIP_ERROR_ROWS");
        resumed.setResumeFromRow(checkpointRows);
        new CSVImporter().run(resumed, contextFor(resumed));

        List<Integer> ids = new ArrayList<>();
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT ID FROM NO_PK_ROWS ORDER BY ID")) {
            while (rows.next()) {
                ids.add(rows.getInt(1));
            }
        }
        assertEquals(totalValid, ids.size(), "resumed PK-less table must have no missing or duplicate rows");
        assertEquals(totalValid, ids.stream().distinct().count(), "no duplicates allowed on PK-less table");
    }

    @Test
    void fastSkipPolicyCountsTrailingConversionRejectedRowsInCheckpoint() throws Exception {
        ImportTaskSpec spec = csvSpec(writeCsv("1,ok", "bad_int,rejected", "also_bad,rejected"));
        spec.setFailurePolicy("SKIP_ERROR_ROWS");
        TaskExecutionContextImpl context = contextFor(spec);

        new CSVImporter().run(spec, context);

        assertEquals(List.of(1), importedIds());
        assertEquals(3L, ImportCheckpoint.fromJson(storage.get(1L).orElseThrow().getCheckpointJson()).processedRows());
    }

    /**
     * Task storage good enough for the import pipeline; mirrors the stub used by
     * {@code CsvImportPipelineTest}.
     */
    private static final class InMemoryTaskStorage implements TaskStorage {

        private final List<Task> tasks = new ArrayList<>();
        private final List<TaskEvent> events = new ArrayList<>();

        private long sequence;

        @Override
        public Task create(Task task, TaskEvent createdEvent) {
            task.setId(1L);
            task.setStatus(TaskStatus.PENDING.name());
            tasks.add(task);
            createdEvent.setTaskId(task.getId());
            appendEvent(createdEvent);
            return task;
        }

        @Override
        public Optional<Task> get(Long taskId) {
            return tasks.stream().filter(task -> task.getId().equals(taskId)).findFirst();
        }

        @Override
        public PageResponse<Task> list(TaskQuery query) {
            return PageResponse.of(tasks, (long) tasks.size(), 1, 20);
        }

        @Override
        public boolean compareAndSetStatus(Long taskId, String expectedStatus, String targetStatus,
                TaskStatusPatch patch, TaskEvent lifecycleEvent) {
            return true;
        }

        @Override
        public boolean updateProgressIfRunning(Long taskId, TaskProgress progress) {
            return true;
        }

        @Override
        public TaskEvent appendEvent(TaskEvent event) {
            event.setSequence(++sequence);
            events.add(event);
            return event;
        }

        @Override
        public List<TaskEvent> listEvents(Long taskId, long afterSequence, int limit) {
            return events.stream().filter(event -> event.getSequence() > afterSequence).limit(limit).toList();
        }

        @Override
        public List<TaskEvent> listEventsBefore(Long taskId, Long beforeSequence, int limit) {
            return events.stream().filter(event -> beforeSequence == null || event.getSequence() < beforeSequence)
                    .toList();
        }

        @Override
        public List<Task> listNonTerminalTasks() {
            return List.of();
        }

        @Override
        public boolean deleteTerminalTask(Long taskId, Runnable commitAction) {
            return false;
        }

        @Override
        public boolean saveCheckpoint(Long taskId, String checkpointJson) {
            Task task = get(taskId).orElse(null);
            if (task == null || checkpointJson == null) {
                return false;
            }
            // Terminal tasks are accepted: cancellation persists the status before the workers drain.
            task.setCheckpointJson(checkpointJson);
            return true;
        }

        @Override
        public boolean attachErrorArtifact(Long taskId, String errorArtifactId) {
            Task task = get(taskId).orElse(null);
            if (task == null) {
                return false;
            }
            task.setErrorArtifactId(errorArtifactId);
            return true;
        }

    }
}
