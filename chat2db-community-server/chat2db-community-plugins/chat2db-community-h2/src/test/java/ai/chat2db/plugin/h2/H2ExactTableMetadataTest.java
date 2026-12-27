package ai.chat2db.plugin.h2;

import java.sql.DriverManager;
import java.util.List;

import ai.chat2db.community.domain.api.model.metadata.Table;
import ai.chat2db.community.domain.api.model.metadata.TableColumn;
import ai.chat2db.spi.model.request.ColumnMetadataRequest;
import ai.chat2db.spi.model.request.TableMetadataRequest;
import ai.chat2db.spi.model.request.TablesPageRequest;
import ai.chat2db.spi.model.request.TablesRequest;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class H2ExactTableMetadataTest {
    private final H2Meta meta = new H2Meta();

    @Test
    void detailAndDdlUseLiteralSchemaAndTableNames() throws Exception {
        try (var source = DriverManager.getConnection("jdbc:h2:mem:");
             var target = DriverManager.getConnection("jdbc:h2:mem:");
             var create = source.createStatement();
             var restore = target.createStatement()) {
            create.execute("CREATE SCHEMA APP_1");
            create.execute("CREATE SCHEMA APPX1");
            create.execute("CREATE TABLE APPX1.A_B (ID INT, REMOTE INT)");
            create.execute("CREATE TABLE APP_1.A0B (ID INT, UNRELATED INT)");
            String db = source.getCatalog();
            for (String name : List.of("A_B", "A%B", "A\\B", "A\\_B")) {
                create.execute("CREATE TABLE APP_1.\"" + name + "\" (ID INT, LOCAL_ID INT)");
                var table = new TablesRequest(db, "APP_1", name);
                var details = new TableMetadataRequest(db, "APP_1", name);
                assertEquals(List.of(name), meta.tables(source, table).stream().map(Table::getName).toList());
                assertEquals(List.of(name), meta.tableNames(source, table));
                assertEquals(List.of("ID", "LOCAL_ID"), meta.columns(source, details).stream()
                    .map(TableColumn::getName).toList());
                assertEquals(1, meta.columns(source, new ColumnMetadataRequest(db, "APP_1", name, "ID")).size());
                restore.execute(meta.tableDDL(source, details));
                try (var rows = restore.executeQuery("SELECT * FROM \"" + name + "\"")) {
                    assertEquals(2, rows.getMetaData().getColumnCount());
                    assertEquals("LOCAL_ID", rows.getMetaData().getColumnName(2));
                }
            }
        }
    }

    @Test
    void unqualifiedTableUsesCurrentSchemaWithoutRestrictingCatalogListings() throws Exception {
        try (var db = DriverManager.getConnection("jdbc:h2:mem:");
             var statement = db.createStatement()) {
            statement.execute("CREATE TABLE PUBLIC.T(ID INT)");
            statement.execute("CREATE SCHEMA S_1");
            statement.execute("SET SCHEMA S_1");
            statement.execute("CREATE TABLE T(LOCAL_ID INT PRIMARY KEY)");
            String catalog = db.getCatalog();
            var all = meta.tables(db, new TablesRequest(catalog, null, null));
            assertEquals(2L, all.stream().filter(table -> "T".equals(table.getName())).count());
            var table = new TablesRequest(catalog, null, "T");
            assertEquals(1, meta.tables(db, table).size());
            assertEquals(List.of("T"), meta.tableNames(db, table));
            var details = new TableMetadataRequest(catalog, null, "T");
            assertEquals(List.of("LOCAL_ID"), meta.columns(db, details).stream().map(TableColumn::getName).toList());
            assertEquals(meta.tableDDL(db, new TableMetadataRequest(catalog, "S_1", "T")), meta.tableDDL(db, details));
        }
    }

    @Test
    void metadataPatternsUseBackslashEvenWithACustomSqlEscape() throws Exception {
        try (var db = DriverManager.getConnection("jdbc:h2:mem:;DEFAULT_ESCAPE=!");
             var statement = db.createStatement()) {
            statement.execute("CREATE TABLE A_B(C_D INT, C0D INT)");
            statement.execute("CREATE TABLE \"A!_B\"(OTHER INT)");
            var request = new TablesRequest(db.getCatalog(), "PUBLIC", "A_B");
            assertEquals(List.of("A_B"), meta.tables(db, request).stream().map(Table::getName).toList());
            var column = new ColumnMetadataRequest(db.getCatalog(), "PUBLIC", "A_B", "C_D");
            assertEquals(List.of("C_D"), meta.columns(db, column).stream().map(TableColumn::getName).toList());
        }
    }

    @Test
    void pagePatternsStillMatchWithinTheSelectedSchema() throws Exception {
        try (var db = DriverManager.getConnection("jdbc:h2:mem:");
             var statement = db.createStatement()) {
            statement.execute("CREATE SCHEMA A_1");
            statement.execute("CREATE SCHEMA A01");
            statement.execute("CREATE TABLE A01.T00(ID INT)");
            statement.execute("CREATE TABLE A_1.T01(ID INT)");
            statement.execute("CREATE TABLE A_1.T02(ID INT)");
            statement.execute("CREATE TABLE A_1.OTHER(ID INT)");
            var page = meta.tables(db, new TablesPageRequest(db.getCatalog(), "A_1", "T_%", 1, 1));
            assertEquals(2L, page.getTotal());
            assertTrue(page.getHasNextPage());
            assertEquals("T01", page.getData().get(0).getName());
            var pastEnd = meta.tables(db, new TablesPageRequest(db.getCatalog(), "A_1", "T_%", 1_073_741_825, 4));
            assertEquals(2L, pastEnd.getTotal());
            assertTrue(pastEnd.getData().isEmpty());
            assertEquals(3, meta.tables(db, new TablesRequest(db.getCatalog(), "A_1", null)).size());
            assertTrue(meta.tables(db, new TablesRequest(db.getCatalog(), "A_1", "T_1")).isEmpty());
        }
    }
}
