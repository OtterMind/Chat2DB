package ai.chat2db.community.web.api.adapter.db.execution;

import ai.chat2db.community.domain.api.config.DBConfig;
import ai.chat2db.community.domain.api.config.DriverConfig;
import ai.chat2db.community.domain.api.model.db.LargeValueReference;
import ai.chat2db.community.domain.api.model.db.LargeValueToken;
import ai.chat2db.community.domain.api.model.request.db.DbCellValueChunkReadRequest;
import ai.chat2db.community.domain.api.model.request.db.DbExecuteResultEnhanceRequest;
import ai.chat2db.community.domain.api.model.result.ExecuteResponse;
import ai.chat2db.community.domain.api.model.result.Header;
import ai.chat2db.community.domain.api.model.result.ResultCell;
import ai.chat2db.community.domain.api.model.result.snapshot.SnapshotReadChunk;
import ai.chat2db.community.domain.api.service.db.IDbExecuteResultEnhanceService;
import ai.chat2db.community.domain.api.service.db.ISqlExecutionStatementListener;
import ai.chat2db.community.domain.api.service.result.IResultSnapshotStore;
import ai.chat2db.community.domain.core.impl.db.DbCellValueServiceImpl;
import ai.chat2db.community.domain.core.impl.db.DbLargeValueTokenServiceImpl;
import ai.chat2db.community.storage.snapshot.FileResultSnapshotStore;
import ai.chat2db.community.tools.exception.BusinessException;
import ai.chat2db.community.tools.util.I18nUtils;
import ai.chat2db.community.web.api.converter.db.DbWebConverterImpl;
import ai.chat2db.community.web.api.model.request.db.SqlEditorExecuteRequest;
import ai.chat2db.community.web.api.model.response.db.ExecuteResultResponse;
import ai.chat2db.spi.DefaultDBManager;
import ai.chat2db.spi.DefaultMetaService;
import ai.chat2db.spi.DefaultSQLExecutor;
import ai.chat2db.spi.IDbManager;
import ai.chat2db.spi.IDbMetaData;
import ai.chat2db.spi.IPlugin;
import ai.chat2db.spi.model.datasource.ConnectInfo;
import ai.chat2db.community.domain.api.model.sql.SqlExecuteRequest;
import ai.chat2db.spi.sql.Chat2DBContext;
import ai.chat2db.spi.sql.ConnectionPool;
import ai.chat2db.spi.sql.ResultCursorLeaseRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.MessageSource;
import org.springframework.context.MessageSourceResolvable;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.io.StringReader;
import java.io.Writer;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SqlExecutionConsumerLeaseTest {

    @Test
    void aValueHandedOverAsAHandleIsReadFromItsCursorOnlyWhenItIsAskedFor(@TempDir Path tempDirectory) throws Exception {
        Path root = tempDirectory.resolve("result-snapshot");
        FileResultSnapshotStore store = new FileResultSnapshotStore(root);
        store.prepareRootDirectory();
        DbLargeValueTokenServiceImpl tokenService = new DbLargeValueTokenServiceImpl(provider(store));
        SqlExecutionConsumer consumer = new SqlExecutionConsumer(request(), new CapturingSink(), new DbWebConverterImpl(),
                tokenService, noopEnhancer(), new SqlExecutionEventContext(), store);

        String text = "租约文本-".repeat(200_000);
        LazyClob clob = new LazyClob(text);
        AtomicBoolean statementClosed = new AtomicBoolean();
        AtomicBoolean connectionClosed = new AtomicBoolean();
        ConnectInfo connectInfo = new ConnectInfo();
        connectInfo.setConnection(connection(connectionClosed));

        ResultCell cell = ResultCell.builder()
                .value("租约…")
                .rawValue(clob)
                .largeValue(true)
                .truncated(true)
                .valueType("TEXT")
                .columnType("CLOB")
                .sizeBytes((long) text.getBytes(StandardCharsets.UTF_8).length)
                .build();
        List<List<ResultCell>> rows = List.of(List.of(ResultCell.of("1"), cell));
        ExecuteResponse result = ExecuteResponse.builder()
                .success(Boolean.TRUE)
                .resultSetId(1)
                .headerList(List.of(Header.builder().name("row").build(),
                        Header.builder().name("payload").columnName("payload").build()))
                .dataList(rows)
                .build();

        ResultCursorLeaseRegistry.begin(connectInfo, statement(statementClosed));
        try {
            consumer.rows(result, rows);
        } finally {
            ResultCursorLeaseRegistry.end();
        }

        assertNotNull(cell.getLargeValueId(), "the client must receive a readable id");
        assertEquals(0, clob.reads(), "leasing a value must not read it");
        assertFalse(statementClosed.get(), "the cursor stays open while the snapshot leases a value");
        try (var entries = Files.list(root)) {
            assertEquals(0L, entries.filter(Files::isDirectory).count(), "a leased value is not written to disk");
        }

        LargeValueToken token = tokenService.requireValid(cell.getLargeValueId());
        String assembled = readAll(store, token);

        assertEquals(text, assembled, "the value must be served from the cursor");
        assertTrue(clob.reads() > 0, "the cursor is really read");

        consumer.close();
        tokenService.releaseTokens(List.of(token.getId()));

        assertTrue(statementClosed.get(), "releasing the last handle closes the cursor");
        assertTrue(connectionClosed.get(), "and gives the connection back");
    }

    @Test
    void aValueBelowTheLeaseThresholdIsCapturedAsBefore(@TempDir Path tempDirectory) {
        Path root = tempDirectory.resolve("result-snapshot");
        FileResultSnapshotStore store = new FileResultSnapshotStore(root);
        store.prepareRootDirectory();
        DbLargeValueTokenServiceImpl tokenService = new DbLargeValueTokenServiceImpl(provider(store));
        SqlExecutionConsumer consumer = new SqlExecutionConsumer(request(), new CapturingSink(), new DbWebConverterImpl(),
                tokenService, noopEnhancer(), new SqlExecutionEventContext(), store);

        String text = "小值-".repeat(5_000);
        LazyClob clob = new LazyClob(text);
        AtomicBoolean statementClosed = new AtomicBoolean();
        ConnectInfo connectInfo = new ConnectInfo();
        connectInfo.setConnection(connection(new AtomicBoolean()));
        ResultCell cell = ResultCell.builder()
                .value("小值…")
                .rawValue(clob)
                .largeValue(true)
                .truncated(true)
                .valueType("TEXT")
                .columnType("CLOB")
                .sizeBytes((long) text.getBytes(StandardCharsets.UTF_8).length)
                .build();
        List<List<ResultCell>> rows = List.of(List.of(ResultCell.of("1"), cell));
        ExecuteResponse result = ExecuteResponse.builder()
                .success(Boolean.TRUE)
                .resultSetId(1)
                .headerList(List.of(Header.builder().name("row").build(),
                        Header.builder().name("payload").columnName("payload").build()))
                .dataList(rows)
                .build();

        ResultCursorLeaseRegistry.begin(connectInfo, statement(statementClosed));
        try {
            consumer.rows(result, rows);
        } finally {
            ResultCursorLeaseRegistry.end();
        }

        LargeValueToken token = tokenService.requireValid(cell.getLargeValueId());
        assertEquals(text, readAll(store, token), "a small value is copied into the snapshot");
        assertTrue(clob.reads() > 0, "capturing reads the handle");
        assertFalse(statementClosed.get(), "nothing was leased, so the executor keeps its own cursor");
    }

    @Test
    void multiStatementStreamingReturnsPooledConnectionOnce(@TempDir Path tempDirectory) throws Exception {
        installFallbackMessageSource();
        String dbType = "H2";
        IPlugin previousPlugin = Chat2DBContext.PLUGIN_MAP.put(dbType, new TestH2Plugin(dbType));
        long dataSourceId = 9801L;
        ConnectInfo connectInfo = new ConnectInfo();
        connectInfo.setDataSourceId(dataSourceId);
        connectInfo.setDbType(dbType);
        connectInfo.setDatabaseName("");
        connectInfo.setSchemaName("PUBLIC");
        DriverConfig driverConfig = new DriverConfig();
        driverConfig.setDbType(dbType);
        connectInfo.setDriverConfig(driverConfig);
        connectInfo.setLastAccessTime(new Date());

        Connection h2 = DriverManager.getConnection("jdbc:h2:mem:multi_stream_lease_pool;MODE=MySQL;DB_CLOSE_DELAY=-1");
        try (Statement stmt = h2.createStatement()) {
            stmt.execute("CREATE TABLE tA (id INT PRIMARY KEY, c CLOB)");
            try (PreparedStatement insert = h2.prepareStatement("INSERT INTO tA (id, c) VALUES (?, ?)")) {
                insert.setInt(1, 1);
                insert.setCharacterStream(2, new StringReader("甲".repeat(1_200_000)), 1_200_000);
                insert.execute();
                insert.setInt(1, 2);
                insert.setCharacterStream(2, new StringReader("乙".repeat(1_200_000)), 1_200_000);
                insert.execute();
            }
        }
        connectInfo.setConnection(h2);
        Method currentGeneration = ConnectionPool.class.getDeclaredMethod("currentGeneration", Long.class);
        currentGeneration.setAccessible(true);
        connectInfo.updatePoolGeneration((Long) currentGeneration.invoke(null, dataSourceId));

        Method getQueue = ConnectionPool.class.getDeclaredMethod("getOrCreateConnectionQueue", Long.class, String.class);
        getQueue.setAccessible(true);
        @SuppressWarnings("unchecked")
        LinkedBlockingQueue<ConnectInfo> queue =
                (LinkedBlockingQueue<ConnectInfo>) getQueue.invoke(null, dataSourceId, connectInfo.getKey());
        queue.clear();

        Path root = tempDirectory.resolve("result-snapshot");
        FileResultSnapshotStore store = new FileResultSnapshotStore(root);
        store.prepareRootDirectory();
        DbLargeValueTokenServiceImpl tokenService = new DbLargeValueTokenServiceImpl(provider(store));
        List<ExecuteResultResponse> capturedResponses = new ArrayList<>();
        ISqlExecutionSink sink = (eventType, message, statementSequence, resultSequence) -> {
            if ("rows".equals(eventType) && message instanceof ExecuteResultResponse response) {
                capturedResponses.add(response);
            }
        };
        SqlExecutionConsumer consumer = new SqlExecutionConsumer(request(), sink, new DbWebConverterImpl(),
                tokenService, noopEnhancer(), new SqlExecutionEventContext(), store);

        Chat2DBContext.putContext(connectInfo);
        try {
            SqlExecuteRequest executeRequest = new SqlExecuteRequest();
            executeRequest.setScript("SELECT c FROM tA WHERE id = 1; SELECT c FROM tA WHERE id = 2;");
            executeRequest.setSingle(false);
            executeRequest.setDataSourceId(dataSourceId);
            executeRequest.setDatabaseName("");
            executeRequest.setSchemaName("PUBLIC");
            DefaultSQLExecutor.getInstance().executeStreaming(executeRequest, consumer,
                    new ISqlExecutionStatementListener() {
                        @Override
                        public void onStatementCreated(Statement statement) {
                        }

                        @Override
                        public void onStatementClosed(Statement statement) {
                        }
                    }, () -> false);
            consumer.close();
            Chat2DBContext.removeContext();

            assertEquals(0, queue.size(), "pooled connection must stay held while snapshots keep tokens");
            List<String> tokenIds = new ArrayList<>();
            for (ExecuteResultResponse response : capturedResponses) {
                if (response.getDataList() == null) {
                    continue;
                }
                for (List<ResultCell> row : response.getDataList()) {
                    for (ResultCell cell : row) {
                        if (cell != null && cell.getLargeValueId() != null) {
                            tokenIds.add(cell.getLargeValueId());
                        }
                    }
                }
            }
            assertEquals(2, tokenIds.size());
            LargeValueToken first = tokenService.requireValid(tokenIds.get(0));
            LargeValueToken second = tokenService.requireValid(tokenIds.get(1));
            assertFalse(first.getSnapshotId().equals(second.getSnapshotId()));

            tokenService.releaseTokens(tokenIds);
            assertEquals(1, queue.size(), "pooled connection must be returned exactly once");
            assertSame(connectInfo, queue.poll());
        } finally {
            ResultCursorLeaseRegistry.releaseAll();
            ResultCursorLeaseRegistry.end();
            Chat2DBContext.removeContext();
            queue.clear();
            if (!h2.isClosed()) {
                h2.close();
            }
            if (previousPlugin == null) {
                Chat2DBContext.PLUGIN_MAP.remove(dbType);
            } else {
                Chat2DBContext.PLUGIN_MAP.put(dbType, previousPlugin);
            }
        }
    }

    @Test
    void leasedReadsRefreshLeaseActivityAndIdleEvictionExpiresCellsAndTokens(@TempDir Path tempDirectory)
            throws Exception {
        Path root = tempDirectory.resolve("result-snapshot");
        FileResultSnapshotStore store = new FileResultSnapshotStore(root);
        store.prepareRootDirectory();
        DbLargeValueTokenServiceImpl tokenService = new DbLargeValueTokenServiceImpl(provider(store));
        DbCellValueServiceImpl cellValueService = new DbCellValueServiceImpl(provider(store));
        SqlExecutionConsumer consumer = new SqlExecutionConsumer(request(), new CapturingSink(), new DbWebConverterImpl(),
                tokenService, noopEnhancer(), new SqlExecutionEventContext(), store);

        String text = "租约保活-".repeat(200_000);
        LazyClob clob = new LazyClob(text);
        ConnectInfo connectInfo = new ConnectInfo();
        connectInfo.setConnection(connection(new AtomicBoolean()));

        ResultCell cell = ResultCell.builder()
                .value("租约…")
                .rawValue(clob)
                .largeValue(true)
                .truncated(true)
                .valueType("TEXT")
                .columnType("CLOB")
                .sizeBytes((long) text.getBytes(StandardCharsets.UTF_8).length)
                .build();
        List<List<ResultCell>> rows = List.of(List.of(ResultCell.of("1"), cell));
        ExecuteResponse result = ExecuteResponse.builder()
                .success(Boolean.TRUE)
                .resultSetId(1)
                .headerList(List.of(Header.builder().name("row").build(),
                        Header.builder().name("payload").columnName("payload").build()))
                .dataList(rows)
                .build();

        ResultCursorLeaseRegistry.begin(connectInfo, statement(new AtomicBoolean()));
        try {
            consumer.rows(result, rows);
        } finally {
            ResultCursorLeaseRegistry.end();
        }

        String tokenId = cell.getLargeValueId();
        LargeValueToken token = tokenService.requireValid(tokenId);
        LargeValueReference reference = LargeValueReference.builder()
                .snapshotId(token.getSnapshotId())
                .rowIndex(token.getRowIndex())
                .columnIndex(token.getColumnIndex())
                .valueType(token.getValueType())
                .columnType(token.getColumnType())
                .build();

        long beforeRead = System.currentTimeMillis();
        Thread.sleep(25L);
        DbCellValueChunkReadRequest readRequest = new DbCellValueChunkReadRequest();
        readRequest.setReference(reference);
        readRequest.setOffset(0L);
        readRequest.setLimit(4096);
        readRequest.setFormat("base64");
        cellValueService.readChunk(readRequest);

        Method evictIdle = ResultCursorLeaseRegistry.class.getDeclaredMethod("evictIdle", long.class);
        evictIdle.setAccessible(true);
        Field idleTimeoutField = ResultCursorLeaseRegistry.class.getDeclaredField("IDLE_TIMEOUT_MS");
        idleTimeoutField.setAccessible(true);
        long idleTimeoutMs = idleTimeoutField.getLong(null);

        assertEquals(0, (int) evictIdle.invoke(null, beforeRead + idleTimeoutMs + 5L),
                "reading must refresh lease lastActivityAt");

        assertEquals(1, (int) evictIdle.invoke(null, System.currentTimeMillis() + idleTimeoutMs + 1000L));
        BusinessException readFailure = assertThrows(BusinessException.class,
                () -> cellValueService.readChunk(readRequest));
        assertEquals("largeCellValue.snapshotExpired", readFailure.getCode());

        BusinessException tokenFailure = assertThrows(BusinessException.class,
                () -> tokenService.requireValid(tokenId));
        assertEquals("largeCellValue.tokenExpired", tokenFailure.getCode());

        consumer.close();
        ResultCursorLeaseRegistry.releaseAll();
    }

    private static void installFallbackMessageSource() throws Exception {
        Field field = I18nUtils.class.getDeclaredField("messageSourceStatic");
        field.setAccessible(true);
        field.set(null, new MessageSource() {
            @Override
            public String getMessage(String code, Object[] args, String defaultMessage, Locale locale) {
                return defaultMessage == null ? code : defaultMessage;
            }

            @Override
            public String getMessage(String code, Object[] args, Locale locale) {
                return code;
            }

            @Override
            public String getMessage(MessageSourceResolvable resolvable, Locale locale) {
                String[] codes = resolvable.getCodes();
                return codes == null || codes.length == 0 ? resolvable.getDefaultMessage() : codes[0];
            }
        });
    }

    private static final class TestH2Plugin implements IPlugin {

        private final DBConfig dbConfig;
        private final IDbMetaData metaData = new DefaultMetaService();
        private final IDbManager dbManager = new DefaultDBManager();

        private TestH2Plugin(String dbType) {
            dbConfig = new DBConfig();
            dbConfig.setDbType(dbType);
            dbConfig.setSupportDatabase(true);
        }

        @Override
        public DBConfig getDBConfig() {
            return dbConfig;
        }

        @Override
        public IDbMetaData getDbMetaData() {
            return metaData;
        }

        @Override
        public IDbManager getDbManager() {
            return dbManager;
        }
    }

    private static String readAll(IResultSnapshotStore store, LargeValueToken token) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        long offset = 0L;
        int guard = 0;
        while (true) {
            SnapshotReadChunk chunk = store.read(token.getSnapshotId(), token.getRowIndex(), token.getColumnIndex(),
                    offset, 256 * 1024);
            byte[] slice = Base64.getDecoder().decode(chunk.getValue());
            bytes.write(slice, 0, slice.length);
            offset = chunk.getNextOffset();
            if (chunk.isEof()) {
                break;
            }
            assertTrue(++guard < 2000, "chunk loop must terminate");
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }

    private static SqlExecutionRequest request() {
        return SqlExecutionRequest.builder()
                .requestUuid("lease-test")
                .sqlEditorRequest(new SqlEditorExecuteRequest())
                .build();
    }

    private static IDbExecuteResultEnhanceService noopEnhancer() {
        return new IDbExecuteResultEnhanceService() {
            @Override
            public void enhance(DbExecuteResultEnhanceRequest dbExecuteResultEnhanceRequest) {
            }
        };
    }

    private static <T> ObjectProvider<T> provider(T instance) {
        return new ObjectProvider<>() {
            @Override
            public T getObject(Object... args) {
                return instance;
            }

            @Override
            public T getIfAvailable() {
                return instance;
            }

            @Override
            public T getIfUnique() {
                return instance;
            }

            @Override
            public T getObject() {
                return instance;
            }
        };
    }

    private static Statement statement(AtomicBoolean closed) {
        return (Statement) Proxy.newProxyInstance(
                SqlExecutionConsumerLeaseTest.class.getClassLoader(),
                new Class<?>[]{Statement.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "close":
                            closed.set(true);
                            return null;
                        case "isClosed":
                            return closed.get();
                        default:
                            return defaultValue(method.getReturnType());
                    }
                });
    }

    private static Connection connection(AtomicBoolean closed) {
        return (Connection) Proxy.newProxyInstance(
                SqlExecutionConsumerLeaseTest.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "close":
                            closed.set(true);
                            return null;
                        case "isClosed":
                            return closed.get();
                        default:
                            return defaultValue(method.getReturnType());
                    }
                });
    }

    private static Object defaultValue(Class<?> returnType) {
        if (!returnType.isPrimitive()) {
            return null;
        }
        if (returnType == boolean.class) {
            return false;
        }
        if (returnType == int.class) {
            return 0;
        }
        if (returnType == long.class) {
            return 0L;
        }
        return null;
    }

    private static final class LazyClob implements Clob {

        private final String value;
        private int reads;

        private LazyClob(String value) {
            this.value = value;
        }

        private int reads() {
            return reads;
        }

        @Override
        public long length() {
            return value.length();
        }

        @Override
        public String getSubString(long pos, int length) {
            return value.substring((int) pos - 1, (int) pos - 1 + length);
        }

        @Override
        public Reader getCharacterStream() {
            reads++;
            return new StringReader(value);
        }

        @Override
        public InputStream getAsciiStream() {
            throw new UnsupportedOperationException();
        }

        @Override
        public long position(String searchstr, long start) {
            throw new UnsupportedOperationException();
        }

        @Override
        public long position(Clob searchstr, long start) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int setString(long pos, String str) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int setString(long pos, String str, int offset, int len) {
            throw new UnsupportedOperationException();
        }

        @Override
        public OutputStream setAsciiStream(long pos) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Writer setCharacterStream(long pos) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void truncate(long len) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void free() {
        }

        @Override
        public Reader getCharacterStream(long pos, long length) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class CapturingSink implements ISqlExecutionSink {

        private final List<String> events = new ArrayList<>();

        @Override
        public void send(String eventType, Object message, Integer statementSequence, Integer resultSequence) {
            events.add(eventType);
        }
    }
}
