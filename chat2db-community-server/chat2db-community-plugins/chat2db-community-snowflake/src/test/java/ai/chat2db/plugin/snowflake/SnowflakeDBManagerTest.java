package ai.chat2db.plugin.snowflake;

import ai.chat2db.community.domain.api.config.DriverConfig;
import ai.chat2db.community.domain.api.model.datasource.KeyValue;
import ai.chat2db.spi.model.datasource.ConnectInfo;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

class SnowflakeDBManagerTest {

    private final SnowflakeDBManager manager = new SnowflakeDBManager();

    @Test
    void preservesConfiguredDefaultsWhenNoDatabaseOrSchemaIsSelected() {
        ConnectInfo connectInfo = connectInfo(null, " ", List.of(
                keyValue("db", "analytics"), keyValue("schema", "reporting")));

        assertEquals(Map.of("db", "analytics", "schema", "reporting", "JDBC_QUERY_RESULT_FORMAT", "JSON"),
                manager.getJdbcConnectionProperties(connectInfo));
    }

    @Test
    void selectingOnlyDatabasePreservesConfiguredSchema() {
        ConnectInfo connectInfo = connectInfo("warehouse", null, List.of(
                keyValue("db", "analytics"), keyValue("schema", "reporting")));

        assertEquals(Map.of("db", "warehouse", "schema", "reporting", "JDBC_QUERY_RESULT_FORMAT", "JSON"),
                manager.getJdbcConnectionProperties(connectInfo));
    }

    @Test
    void preparesImmutablePropertiesIdempotently() {
        List<KeyValue> configured = List.of(
                keyValue("role", "analyst"),
                keyValue("DB", "stale_database"),
                keyValue("db", "duplicate_database"),
                keyValue("schema", "stale_schema"),
                keyValue("jdbc_query_result_format", "ARROW"));
        ConnectInfo connectInfo = connectInfo("analytics", "reporting", configured);

        Map<String, Object> expected = Map.of("role", "analyst", "db", "analytics",
                "schema", "reporting", "JDBC_QUERY_RESULT_FORMAT", "JSON");
        assertEquals(expected, manager.getJdbcConnectionProperties(connectInfo));
        assertEquals(expected, manager.getJdbcConnectionProperties(connectInfo));
        assertSame(configured, connectInfo.getExtendInfo());
        assertProperties(configured,
                List.of("role", "DB", "db", "schema", "jdbc_query_result_format"),
                List.of("analyst", "stale_database", "duplicate_database", "stale_schema", "ARROW"));
    }

    @Test
    void dropsManagedPropertiesWhenContextIsCleared() {
        ConnectInfo connectInfo = connectInfo("analytics", "reporting", List.of(keyValue("role", "analyst")));
        assertEquals("analytics", manager.getJdbcConnectionProperties(connectInfo).get("db"));
        connectInfo.setDatabaseName(" ");
        connectInfo.setSchemaName(null);

        assertEquals(Map.of("role", "analyst", "JDBC_QUERY_RESULT_FORMAT", "JSON"),
                manager.getJdbcConnectionProperties(connectInfo));
    }

    @Test
    void restoresConfiguredDefaultsAfterClearingTemporarySelection() {
        ConnectInfo connectInfo = connectInfo("temporary", "test", List.of(
                keyValue("DB", "first"), keyValue("db", "analytics"), keyValue("SCHEMA", "reporting")));
        assertEquals(Map.of("db", "temporary", "schema", "test", "JDBC_QUERY_RESULT_FORMAT", "JSON"),
                manager.getJdbcConnectionProperties(connectInfo));
        connectInfo.setDatabaseName(null);
        connectInfo.setSchemaName("");
        assertEquals(Map.of("db", "analytics", "schema", "reporting", "JDBC_QUERY_RESULT_FORMAT", "JSON"),
                manager.getJdbcConnectionProperties(connectInfo));
    }

    @Test
    void fallsBackToDriverPropertiesWhenConfiguredPropertiesAreMissing() {
        DriverConfig driverConfig = new DriverConfig();
        driverConfig.setExtendInfo(List.of(
                keyValue("warehouse", "compute_wh"),
                keyValue("role", "analyst"),
                keyValue("db", "analytics"),
                keyValue("schema", "reporting")));

        assertDriverFallback(null, driverConfig);
        assertDriverFallback(List.of(), driverConfig);
    }

    private void assertDriverFallback(List<KeyValue> configured, DriverConfig driverConfig) {
        ConnectInfo connectInfo = connectInfo(null, null, configured);
        connectInfo.setDriverConfig(driverConfig);
        assertEquals(Map.of("warehouse", "compute_wh", "role", "analyst", "db", "analytics",
                "schema", "reporting", "JDBC_QUERY_RESULT_FORMAT", "JSON"),
                manager.getJdbcConnectionProperties(connectInfo));
        assertSame(configured, connectInfo.getExtendInfo());
    }

    private static ConnectInfo connectInfo(String database, String schema, List<KeyValue> extendInfo) {
        ConnectInfo connectInfo = new ConnectInfo();
        connectInfo.setDatabaseName(database);
        connectInfo.setSchemaName(schema);
        connectInfo.setExtendInfo(extendInfo);
        return connectInfo;
    }

    private static KeyValue keyValue(String key, String value) {
        KeyValue keyValue = new KeyValue();
        keyValue.setKey(key);
        keyValue.setValue(value);
        return keyValue;
    }

    private static void assertProperties(List<KeyValue> properties, List<String> keys, List<String> values) {
        assertEquals(keys, properties.stream().map(KeyValue::getKey).toList());
        assertEquals(values, properties.stream().map(KeyValue::getValue).toList());
    }
}
