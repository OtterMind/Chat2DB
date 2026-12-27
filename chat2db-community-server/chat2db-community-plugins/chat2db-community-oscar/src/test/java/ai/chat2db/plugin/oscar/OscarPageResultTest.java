package ai.chat2db.plugin.oscar;

import ai.chat2db.community.domain.api.config.DBConfig;
import ai.chat2db.community.domain.api.model.result.ExecuteResponse;
import ai.chat2db.community.domain.api.model.result.Header;
import ai.chat2db.community.domain.api.model.result.ResultCell;
import ai.chat2db.community.domain.api.model.sql.SimpleSqlStatement;
import ai.chat2db.community.domain.api.model.sql.SqlExecuteRequest;
import ai.chat2db.community.domain.api.service.db.ISqlExecutionResultConsumer;
import ai.chat2db.community.domain.api.service.db.ISqlExecutionStatementListener;
import ai.chat2db.spi.DefaultSQLExecutor;
import ai.chat2db.spi.model.datasource.ConnectInfo;
import ai.chat2db.spi.model.value.JDBCDataValue;
import ai.chat2db.spi.sql.Chat2DBContext;
import com.alibaba.druid.DbType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OscarPageResultTest {

    private static final String SQL = "SELECT ID, LABEL FROM SAMPLE_ROWS ORDER BY ID";
    private final DefaultSQLExecutor executor = new DefaultSQLExecutor() {
        // The separate SQL syntax plugin isn't on the Oscar module's test classpath.
        @Override
        protected List<SimpleSqlStatement> buildSimpleSqlStatements(SqlExecuteRequest request, DbType dbType,
                                                                     String type, DBConfig dbConfig) {
            return List.of(new SimpleSqlStatement(request.getScript()));
        }
    };
    private Connection connection;

    @BeforeEach
    void setUp() throws Exception {
        // Exercise the Oscar plugin's actual paging SQL against an isolated ROWNUM-capable JDBC database.
        connection = DriverManager.getConnection("jdbc:h2:mem:;MODE=Oracle");
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE SAMPLE_ROWS (ID INT PRIMARY KEY, LABEL VARCHAR(10))");
            statement.execute("INSERT INTO SAMPLE_ROWS VALUES (11, 'one'), (22, 'two')");
        }
        ConnectInfo info = new ConnectInfo();
        info.setDbType("OSCAR");
        info.setDriverConfig(Chat2DBContext.getDefaultDriverConfig("OSCAR"));
        info.setConnection(connection);
        Chat2DBContext.putContext(info);
    }

    @AfterEach
    void tearDown() throws Exception {
        Chat2DBContext.removeContext();
        connection.close();
    }

    @Test
    void pageTwoAndCurrentPageExportOmitOnlyTheAppendedRowId() {
        ExecuteResponse result = executor.execute(page("SELECT ID AS CAHT2DB_AUTO_ROW_ID, LABEL FROM SAMPLE_ROWS ORDER BY ID", 2)).get(0);
        assertTrue(result.getSql().contains("ROWNUM CHAT2DB_AUTO_ROW_ID"));
        assertEquals(List.of("CAHT2DB_AUTO_ROW_ID", "LABEL"), result.getHeaderList().stream().skip(1).map(Header::getName).toList());
        assertEquals(List.of("2", "22", "two"), values(result.getDataList().get(0)));
        assertExport(" \r\n" + result.getSql() + ";\n", List.of("CAHT2DB_AUTO_ROW_ID", "LABEL"), List.of("22", "two"));
    }

    @Test
    void exportRecognizesOnlyAPageWrapperAtTheStartOfTheStatement() {
        String wrapper = " \r\n\tselect * from (\n SELECT TMP_PAGE.*,\t rownum CHAT2DB_AUTO_ROW_ID FROM ( "
                + SQL + " ) TMP_PAGE WHERE ROWNUM <= 2 ) WHERE CHAT2DB_AUTO_ROW_ID > 1;\r\n";
        assertExport(wrapper, List.of("ID", "LABEL"), List.of("22", "two"));
        assertExport("SELECT * FROM (" + wrapper.strip().replace(";", "") + ") USER_ROWS",
                List.of("ID", "LABEL", "CHAT2DB_AUTO_ROW_ID"), List.of("22", "two", "2"));
    }

    @Test
    void exportKeepsUserColumnWhenUnionBranchesOnlyMatchPartsOfAWrapper() {
        String sql = "SELECT * FROM (SELECT TMP_PAGE.*, ROWNUM CHAT2DB_AUTO_ROW_ID FROM ("
                + "SELECT ID FROM SAMPLE_ROWS WHERE 1=0) TMP_PAGE) UNION ALL "
                + "SELECT * FROM (SELECT TMP_PAGE.* FROM (SELECT ID, 999 AS CHAT2DB_AUTO_ROW_ID "
                + "FROM SAMPLE_ROWS WHERE ID = 22) TMP_PAGE WHERE ROWNUM <= 2 ) WHERE CHAT2DB_AUTO_ROW_ID > 1";
        assertExport(sql, List.of("ID", "CHAT2DB_AUTO_ROW_ID"), List.of("22", "999"));
    }

    @Test
    void exportOmitsTheHelperWhenTheUnionIsInsideThePage() {
        String sql = "SELECT * FROM (SELECT TMP_PAGE.*, ROWNUM CHAT2DB_AUTO_ROW_ID FROM ("
                + "SELECT ID, ')' AS LABEL FROM SAMPLE_ROWS WHERE ID = 11 UNION ALL "
                + "SELECT ID, UPPER('a''b') FROM SAMPLE_ROWS WHERE ID = 22 /* ) */ ORDER BY ID\n"
                + ") TMP_PAGE WHERE ROWNUM <= 2 ) WHERE CHAT2DB_AUTO_ROW_ID > 1";
        assertExport(sql, List.of("ID", "LABEL"), List.of("22", "A'B"));
    }

    @Test
    void firstPageAndRawExportKeepBothUserAliases() {
        String sql = "SELECT ID AS CHAT2DB_AUTO_ROW_ID, LABEL AS CAHT2DB_AUTO_ROW_ID FROM SAMPLE_ROWS WHERE ID = 11";
        ExecuteResponse result = executor.execute(page(sql, 1)).get(0);
        List<String> aliases = List.of("CHAT2DB_AUTO_ROW_ID", "CAHT2DB_AUTO_ROW_ID");
        assertEquals(aliases, result.getHeaderList().stream().skip(1).map(Header::getName).toList());
        assertEquals(List.of("1", "11", "one"), values(result.getDataList().get(0)));
        assertExport(sql, aliases, List.of("11", "one"));
    }

    @Test
    void exportKeepsUserRowNumbersWithoutTheOuterPageFilter() {
        String sql = "SELECT * FROM ( SELECT TMP_PAGE.*, ROWNUM CHAT2DB_AUTO_ROW_ID FROM ( "
                + "SELECT ID FROM SAMPLE_ROWS WHERE ID = 11 ) TMP_PAGE )";
        assertExport(sql, List.of("ID", "CHAT2DB_AUTO_ROW_ID"), List.of("11", "1"));
        assertExport(sql + " WHERE CHAT2DB_AUTO_ROW_ID > 0",
                List.of("ID", "CHAT2DB_AUTO_ROW_ID"), List.of("11", "1"));
    }

    @Test
    void exportKeepsUserRowNumbersStartingAtZero() {
        // The first page never adds a ROWNUM helper.
        String sql = "SELECT * FROM (  SELECT TMP_PAGE.*, ROWNUM CHAT2DB_AUTO_ROW_ID FROM ( \n"
                + "SELECT ID FROM SAMPLE_ROWS WHERE ID = 11\n ) TMP_PAGE WHERE ROWNUM <= 1 ) WHERE CHAT2DB_AUTO_ROW_ID > 0";
        assertExport(sql, List.of("ID", "CHAT2DB_AUTO_ROW_ID"), List.of("11", "1"));
    }

    @Test
    void exportKeepsWindowAliasesOutsideTheGeneratedWrappers() {
        String sql = "SELECT * FROM (SELECT TMP_PAGE.*, ROW_NUMBER() OVER() AS CHAT2DB_AUTO_ROW_ID FROM (\n"
                + "SELECT ID FROM SAMPLE_ROWS WHERE ID = 11\n) TMP_PAGE) TMP_PAGE WHERE CHAT2DB_AUTO_ROW_ID BETWEEN 1 AND 10";
        assertExport(sql, List.of("ID", "CHAT2DB_AUTO_ROW_ID"), List.of("11", "1"));
        assertExport(sql.replace("CHAT2DB", "CAHT2DB"), List.of("ID", "CAHT2DB_AUTO_ROW_ID"), List.of("11", "1"));
        assertExport(sql.replace("OVER()", "OVER(ORDER BY (SELECT NULL))"),
                List.of("ID", "CHAT2DB_AUTO_ROW_ID"), List.of("11", "1"));
    }

    @Test
    void streamingExcludesTheHelperFromBothMetadataAndBatches() throws Exception {
        List<String> headers = new ArrayList<>();
        List<List<String>> rows = new ArrayList<>();
        executor.executeStreaming(page(SQL, 2), new ISqlExecutionResultConsumer() {
            public void statementStarted(String sql, String originalSql, String comment) {}
            public void resultStarted(ExecuteResponse result) {
                assertTrue(result.getSql().contains("ROWNUM CHAT2DB_AUTO_ROW_ID"));
                headers.addAll(names(result.getHeaderList()));
            }
            public void rows(ExecuteResponse result, List<List<ResultCell>> batch) {
                batch.forEach(row -> rows.add(values(row)));
            }
            public void resultFinished(ExecuteResponse result) {}
            public void updateCount(ExecuteResponse result) {}
            public void statementFinished(String sql, long duration) {}
        }, new ISqlExecutionStatementListener() {
            public void onStatementCreated(Statement statement) {}
            public void onStatementClosed(Statement statement) {}
        }, () -> false);
        assertEquals(List.of("ID", "LABEL"), headers.subList(1, headers.size()));
        assertEquals(List.of(List.of("2", "22", "two")), rows);
    }

    private void assertExport(String sql, List<String> expectedNames, List<String> expectedRow) {
        List<String> headers = new ArrayList<>();
        List<List<String>> rows = new ArrayList<>();
        executor.execute(connection, sql, columns -> headers.addAll(names(columns)), rows::add,
                JDBCDataValue::getString, false);
        assertEquals(expectedNames, headers);
        assertEquals(List.of(expectedRow), rows);
    }

    private static SqlExecuteRequest page(String sql, int pageNo) {
        SqlExecuteRequest request = new SqlExecuteRequest();
        request.setSingle(true);
        request.setScript(sql);
        request.setPageNo(pageNo);
        request.setPageSize(1);
        return request;
    }

    private static List<String> names(List<Header> headers) {
        return headers.stream().map(Header::getName).toList();
    }

    private static List<String> values(List<ResultCell> row) {
        return row.stream().map(ResultCell::getValue).toList();
    }
}
