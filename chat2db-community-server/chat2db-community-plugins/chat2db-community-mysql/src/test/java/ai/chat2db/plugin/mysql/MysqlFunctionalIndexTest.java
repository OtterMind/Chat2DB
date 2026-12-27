package ai.chat2db.plugin.mysql;

import ai.chat2db.community.domain.api.config.DriverConfig;
import ai.chat2db.community.domain.api.config.TableBuilderConfig;
import ai.chat2db.community.domain.api.model.metadata.Table;
import ai.chat2db.community.domain.api.model.metadata.TableColumn;
import ai.chat2db.community.domain.api.model.metadata.TableIndex;
import ai.chat2db.community.domain.api.model.metadata.TableIndexColumn;
import ai.chat2db.plugin.mysql.builder.MysqlSqlBuilder;
import ai.chat2db.plugin.mysql.enums.type.MysqlIndexTypeEnum;
import ai.chat2db.spi.model.datasource.ConnectInfo;
import ai.chat2db.spi.sql.Chat2DBContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MysqlFunctionalIndexTest {
    private static final String REGION = "CAST(attributes->>'$.region' AS CHAR(16))";
    private static final String IDS = "CAST(JSON_EXTRACT(attributes, '$.ids') AS UNSIGNED ARRAY)";
    private final ConnectInfo connection = new ConnectInfo();

    @BeforeEach
    void connect() {
        connection.setDbType("MYSQL");
        connection.setDbVersion("8.0.17");
        connection.setDriverConfig(new DriverConfig());
        Chat2DBContext.putContext(connection);
    }

    @AfterEach
    void disconnect() {
        Chat2DBContext.removeContext();
    }

    @Test
    void createPreservesMixedKeyOrderAndQuoting() {
        TableIndexColumn regular = TableIndexColumn.builder().columnName("co`de").subPart(8L).ascOrDesc("desc").build();
        TableIndex index = index(part(REGION), regular, part(IDS));
        index.setType("Unique");
        Table table = table(index);
        table.setColumnList(List.of(TableColumn.builder().name("attributes").columnType("JSON").build(),
                TableColumn.builder().name("co`de").columnType("VARCHAR").columnSize(32).build()));
        String sql = new MysqlSqlBuilder().buildCreateTable(table, TableBuilderConfig.defaultConfig());
        assertTrue(sql.contains("UNIQUE INDEX `idx` ((" + REGION + "),`co``de`(8) DESC,(" + IDS + "))"), sql);
    }

    @Test
    void onlyTheBuilderWrapsAnEntireExpression() {
        for (String expression : List.of("LOWER(code)", "`qty` * 3", "(qty + 1) * (qty + 2)",
                "concat(`col)`, 'a(''b')", IDS)) {
            for (String input : List.of(expression, "(" + expression + ")", "( ( " + expression + " ) )")) {
                assertEquals("INDEX `idx` ((" + expression + "))",
                        MysqlIndexTypeEnum.NORMAL.buildIndexScript(index(part(input))), input);
            }
        }
        rejects(part("(qty, code)"));
        rejects(part("(".repeat(65) + "qty + 1" + ")".repeat(65)));
        rejects(part("(" + IDS + ")"), part(IDS));
        connection.setDbVersion("8.0.16");
        rejects(part("(" + IDS + ")"));
    }

    @Test
    void alteringTheExpressionAndVisibilityRequiresARebuild() {
        Table before = table(index(part("LOWER(code)")));
        TableIndex after = index(part("UPPER(code)"));
        after.setVisible(false);
        after.setEditStatus("MODIFY");
        var builder = new MysqlSqlBuilder();
        String sql = builder.buildAlterTable(before, table(after));
        assertTrue(sql.contains("DROP INDEX `idx`"), sql);
        assertTrue(sql.contains("ADD INDEX `idx` ((UPPER(code))) INVISIBLE"), sql);
        after.setColumnList(List.of(part("LOWER(code)")));
        assertTrue(builder.buildAlterTable(before, table(after)).contains("ALTER INDEX `idx` INVISIBLE"));
    }

    @Test
    void gatesCapabilitiesByDialectAndVersion() {
        assertFalse(MysqlVersionSupport.supportsFunctionalIndexes(null));
        assertFalse(MysqlVersionSupport.supportsFunctionalIndexes("10.11.5-MariaDB"));
        assertTrue(MysqlVersionSupport.supportsMultiValuedIndexes("8.4.0"));
        connection.setDbVersion("8.0.12");
        rejects(part(REGION));
        connection.setDbVersion("8.0.13-commercial");
        assertEquals("INDEX `idx` ((" + REGION + "))", MysqlIndexTypeEnum.NORMAL.buildIndexScript(index(part(REGION))));
        connection.setDbVersion("8.0.16");
        rejects(part(IDS));
        connection.setDbVersion("8.0.17");
        assertEquals(IDS, MysqlIndexExpressionValidator.validate(IDS));
        connection.setDbType("TIDB");
        rejects(part(REGION));
        assertEquals("INDEX `idx` (`a``b`)", MysqlIndexTypeEnum.NORMAL.buildIndexScript(
                index(TableIndexColumn.builder().columnName("a`b").build())));
    }

    @Test
    void handlesJsonValueAndArrayCastsWithPrecision() {
        String json = "JSON_VALUE(attributes, '$.id' RETURNING UNSIGNED)";
        rejects(part(json));
        connection.setDbVersion("8.0.21");
        rejects(part("JSON_VALUE(attributes, '$.id' RETURNING INVALID)"));
        rejects(part("JSON_VALUE(attributes, '$.id' RETURNING UNSIGNED), extra"));
        for (String expression : List.of(json, "COALESCE(" + json + ", 0)", "EXTRACT(YEAR FROM created_at)",
                "JSON_VALUE(attributes, '$.amount' RETURNING DOUBLE NULL ON EMPTY ERROR ON ERROR)",
                "CAST(attributes->'$.names' AS CHAR(24) ARRAY)",
                "CAST(attributes->'$.prices' AS DECIMAL(12, 2) ARRAY)")) {
            assertEquals(expression, MysqlIndexExpressionValidator.validate(expression));
        }
    }

    @Test
    void preservesJsonValueDefaultsFromShowIndex() {
        connection.setDbVersion("8.0.46");
        String path = "json_value(`data`, _utf8mb4'$.city' ";
        String stored = path + "returning char(30) default _utf8mb4'O\\'Neil' on empty)";
        assertEquals(path + "returning char(30) default _utf8mb4'O''Neil' on empty)",
                MysqlIndexExpressionValidator.validate(stored));
        for (String suffix : List.of("returning signed default '10' on empty default '20' on error",
                "default 'unknown' on empty", "returning unsigned default '0' on error")) {
            String expression = path + suffix + ")";
            assertEquals(expression, MysqlIndexExpressionValidator.validate(expression));
        }
        for (String suffix : List.of("default code on empty", "default '0' on error default '1' on empty",
                "returning unsigned default '1' on empty, code", "default 'x' on empty /* comment */")) {
            rejects(part(path + suffix + ")"));
        }
    }

    @Test
    void rejectsMalformedOrAmbiguousKeyParts() {
        for (String input : List.of("", "  ", "id", "lower(", "a +", "a,b", "lower(code) DESC",
                "lower(code)); SELECT 1", "lower(code) /* text */", "lower(code) -- text",
                "lower(code) # text", "length(@value)", "abs((select 1))", "((a,b))",
                "now()", "RAND(id)", "code + SUM(id)", "1 + 2", "CAST(attributes AS BINARY(4) ARRAY)",
                "CAST(attributes AS JSON ARRAY)", "CAST(attributes AS UNKNOWN ARRAY)",
                "lower(code)), ADD KEY i ((code)", "concat(code, 'unterminated)", "(".repeat(1000))) {
            assertThrows(IllegalArgumentException.class, () -> MysqlIndexExpressionValidator.validate(input), input);
        }
        rejects(part(null));
        rejects(TableIndexColumn.builder().columnName("id").expression(REGION).build());
        rejects(TableIndexColumn.builder().expression(REGION).subPart(1L).build());
        rejects(TableIndexColumn.builder().expression(IDS).ascOrDesc("ASC").build());
        rejects(part(IDS), part(IDS));
        for (var type : List.of(MysqlIndexTypeEnum.PRIMARY_KEY, MysqlIndexTypeEnum.SPATIAL, MysqlIndexTypeEnum.FULLTEXT)) {
            assertThrows(IllegalArgumentException.class, () -> type.buildIndexScript(index(part(REGION))));
        }
    }

    @Test
    void keepsDelimitersInsideQuotesAndEscapesStringQuotesUnambiguously() {
        String expression = "concat(`a``b`, 'it\\'s /* not a comment */; )')";
        assertEquals("concat(`a``b`, 'it''s /* not a comment */; )')", MysqlIndexExpressionValidator.validate(expression));
    }

    private static TableIndexColumn part(String sql) {
        return TableIndexColumn.builder().expression(sql).build();
    }

    private static TableIndex index(TableIndexColumn... parts) {
        return TableIndex.builder().name("idx").oldName("idx").visible(true).type("Normal").columnList(List.of(parts)).build();
    }

    private static Table table(TableIndex index) {
        return Table.builder().name("samples").columnList(List.of()).indexList(List.of(index)).build();
    }

    private static void rejects(TableIndexColumn... parts) {
        assertThrows(IllegalArgumentException.class, () -> MysqlIndexTypeEnum.NORMAL.buildIndexScript(index(parts)));
    }
}
