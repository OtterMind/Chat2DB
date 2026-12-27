package ai.chat2db.plugin.mysql;

import ai.chat2db.community.domain.api.config.DriverConfig;
import ai.chat2db.community.domain.api.config.TableBuilderConfig;
import ai.chat2db.community.domain.api.model.metadata.Table;
import ai.chat2db.community.domain.api.model.metadata.TableColumn;
import ai.chat2db.community.domain.api.model.metadata.TableIndex;
import ai.chat2db.community.domain.api.model.metadata.TableIndexColumn;
import ai.chat2db.plugin.mysql.builder.MysqlSqlBuilder;
import ai.chat2db.spi.model.datasource.ConnectInfo;
import ai.chat2db.spi.sql.Chat2DBContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Set MYSQL_TEST_URL to a disposable MySQL 8.0.17+ schema and provide MYSQL_TEST_USER
 * and MYSQL_TEST_PASSWORD. The test creates and drops only its own randomly named table.
 */
@EnabledIfEnvironmentVariable(named = "MYSQL_TEST_URL", matches = "jdbc:mysql:.+")
class MysqlFunctionalIndexNativeTest {
    private final MysqlSqlBuilder builder = new MysqlSqlBuilder();
    private final String tableName = "chat2db_idx_" + UUID.randomUUID().toString().replace("-", "");

    @Test
    void createReloadEditRenameAndDropMixedIndex() throws Exception {
        try (Connection connection = DriverManager.getConnection(System.getenv("MYSQL_TEST_URL"),
                System.getenv("MYSQL_TEST_USER"), System.getenv("MYSQL_TEST_PASSWORD"));
             var statement = connection.createStatement()) {
            assertNotNull(connection.getCatalog(), "Choose a disposable schema in MYSQL_TEST_URL");
            ConnectInfo info = new ConnectInfo();
            info.setDbType("MYSQL");
            info.setDbVersion(connection.getMetaData().getDatabaseProductVersion());
            info.setDriverConfig(new DriverConfig());
            info.setConnection(connection);
            Chat2DBContext.putContext(info);

            TableIndex mixed = TableIndex.builder().name("idx_mix").type("Normal").columnList(List.of(
                    TableIndexColumn.builder().columnName("code").ascOrDesc("DESC").build(),
                    TableIndexColumn.builder().expression("qty * 3").ascOrDesc("ASC").build(),
                    TableIndexColumn.builder().expression("CAST(data->'$.ids' AS UNSIGNED ARRAY)").build())).build();
            Table initial = table(mixed);
            initial.setColumnList(List.of(
                    TableColumn.builder().name("code").columnType("VARCHAR").columnSize(50).build(),
                    TableColumn.builder().name("qty").columnType("INT").build(),
                    TableColumn.builder().name("data").columnType("JSON").build()));
            initial.setEngine("InnoDB");
            statement.execute(builder.buildCreateTable(initial, TableBuilderConfig.defaultConfig()));
            try {
                statement.execute("INSERT INTO " + tableName
                        + " (code, qty, data) VALUES ('abc', 7, JSON_OBJECT('ids', JSON_ARRAY(1, 2), 'rank', 9))");
                TableIndex stored = readIndex(connection, "idx_mix");
                assertEquals("`qty` * 3", stored.getColumnList().get(1).getExpression());
                assertEquals("ASC", stored.getColumnList().get(1).getAscOrDesc());

                // Edit the JSON round trip of SHOW INDEX, not the original creation request.
                ObjectMapper mapper = new ObjectMapper();
                TableIndex draft = mapper.readValue(mapper.writeValueAsBytes(stored), TableIndex.class);
                draft.setName("idx_edited");
                draft.setEditStatus("MODIFY");
                draft.getColumnList().get(1).setExpression("((CAST(data->>'$.rank' AS UNSIGNED)))");
                draft.getColumnList().get(1).setAscOrDesc("DESC");
                String alter = builder.buildAlterTable(table(stored), table(draft));
                assertTrue(alter.contains(",(CAST(data->>'$.rank' AS UNSIGNED)) DESC,"), alter);
                statement.execute(alter);

                TableIndex edited = readIndex(connection, "idx_edited");
                assertTrue(edited.getColumnList().get(1).getExpression().contains("$.rank"));
                assertEquals("DESC", edited.getColumnList().get(1).getAscOrDesc());
                assertEquals(stored.getColumnList().get(2).getExpression(), edited.getColumnList().get(2).getExpression());
                TableIndex deleted = mapper.readValue(mapper.writeValueAsBytes(edited), TableIndex.class);
                deleted.setEditStatus("DELETE");
                statement.execute(builder.buildAlterTable(table(edited), table(deleted)));
                assertTrue(indexes(connection).isEmpty());
                try (var rows = statement.executeQuery("SELECT qty FROM " + tableName)) {
                    assertTrue(rows.next());
                    assertEquals(7, rows.getInt(1));
                    assertFalse(rows.next());
                }
            } finally {
                statement.execute("DROP TABLE " + tableName);
            }
        } finally {
            Chat2DBContext.removeContext();
        }
    }

    private Table table(TableIndex... indexes) {
        return Table.builder().name(tableName).columnList(List.of()).indexList(List.of(indexes)).build();
    }

    private List<TableIndex> indexes(Connection connection) throws SQLException {
        return new MysqlMetaData().indexes(connection, connection.getCatalog(), null, tableName);
    }

    private TableIndex readIndex(Connection connection, String name) throws SQLException {
        List<TableIndex> indexes = indexes(connection);
        assertEquals(1, indexes.size());
        TableIndex index = indexes.get(0);
        assertEquals(name, index.getName());
        assertEquals(name, index.getOldName());
        var parts = index.getColumnList();
        assertEquals(3, parts.size());
        assertEquals("code", parts.get(0).getColumnName());
        assertEquals("DESC", parts.get(0).getAscOrDesc());
        assertNull(parts.get(1).getColumnName());
        assertTrue(parts.get(2).getExpression().contains("$.ids"));
        assertTrue(MysqlIndexExpressionValidator.isMultiValued(parts.get(2).getExpression()));
        assertNull(parts.get(2).getAscOrDesc());
        return index;
    }
}
