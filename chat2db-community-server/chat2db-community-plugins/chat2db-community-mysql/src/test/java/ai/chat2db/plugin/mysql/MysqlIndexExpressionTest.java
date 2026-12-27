package ai.chat2db.plugin.mysql;

import org.junit.jupiter.api.Test;

import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MysqlIndexExpressionTest {

    private final UnaryOperator<String> formatter = new MysqlPlugin().getDbMetaData().indexExpressionFormatter().orElseThrow();

    @Test
    void normalizesScalarAndMultiValuedKeysFromStatistics() {
        checkJsonKey("_latin1", "$.regionId", "unsigned");
        checkJsonKey("_utf8mb4", "$.ids", "unsigned array");
    }

    @Test
    void decodesExactlyOneLayerForQuotedJsonMembers() {
        checkJsonKey("_utf8mb4", "$.\"a\\'b\"", "unsigned");
        checkJsonKey("_utf8mb4", "$.\"a" + "\\".repeat(4) + "b\"", "unsigned");
        String trailing = "concat(`name`,_latin1'value" + "\\".repeat(2) + "')";
        assertEquals("(" + trailing + ")", formatter.apply(escaped(trailing)));
    }

    @Test
    void wrapsTheWholeKeyEvenWhenOperandsAreParenthesized() {
        assertEquals("((a + b) * (c + d))", formatter.apply("(a + b) * (c + d)"));
        assertEquals("(lower(`name`))", formatter.apply("lower(`name`)"));
    }

    @Test
    void preservesOuterParenthesesAndIgnoresQuotedParentheses() {
        String sql = "(concat(`a)``(`,_utf8mb4'hi)\\'there'))";
        assertEquals(sql, formatter.apply(escaped(sql)));
        assertEquals("(`field` * 3)", formatter.apply("(`field` * 3)"));
    }

    @Test
    void decodesMetadataInsideQuotedIdentifiers() {
        String sql = "concat(`a'field`,`a\\field`,`a\"field`)";
        assertEquals("(" + sql + ")", formatter.apply(escaped(sql)));
    }

    @Test
    void leavesOtherPluginsAlone() {
        assertTrue(new MysqlMetaData().indexExpressionFormatter().isEmpty());
    }

    private void checkJsonKey(String charset, String path, String type) {
        String sql = "cast(json_extract(`attributes`," + charset + "'" + path + "') as " + type + ")";
        String key = formatter.apply(escaped(sql));
        assertEquals("(" + sql + ")", key);
    }

    private static String escaped(String sql) {
        return sql.replace("\\", "\\\\").replace("'", "\\'");
    }
}
