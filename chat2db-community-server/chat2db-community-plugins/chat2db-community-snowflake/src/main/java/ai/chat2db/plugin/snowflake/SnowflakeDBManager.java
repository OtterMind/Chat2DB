package ai.chat2db.plugin.snowflake;

import ai.chat2db.plugin.snowflake.identifier.SnowflakeIdentifierProcessor;
import ai.chat2db.spi.IDbManager;
import ai.chat2db.spi.DefaultDBManager;
import ai.chat2db.community.domain.api.model.datasource.KeyValue;
import ai.chat2db.spi.sql.Chat2DBContext;
import ai.chat2db.spi.model.datasource.ConnectInfo;
import ai.chat2db.spi.DefaultSQLExecutor;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static ai.chat2db.plugin.snowflake.constant.SnowflakeDBManagerConstants.*;
public class SnowflakeDBManager extends DefaultDBManager implements IDbManager {

    private static final String DATABASE_PROPERTY = "db";
    private static final String SCHEMA_PROPERTY = "schema";
    private static final String QUERY_RESULT_FORMAT_PROPERTY = "JDBC_QUERY_RESULT_FORMAT";
    private static final String QUERY_RESULT_FORMAT_JSON = "JSON";

    @Override
    protected Map<String, Object> getJdbcConnectionProperties(ConnectInfo connectInfo) {
        List<KeyValue> configuredExtendInfo = connectInfo.getExtendInfo();
        if ((configuredExtendInfo == null || configuredExtendInfo.isEmpty()) && connectInfo.getDriverConfig() != null) {
            configuredExtendInfo = connectInfo.getDriverConfig().getExtendInfo();
        }
        // Context selections apply to this connection only, never to the saved defaults.
        Map<String, Object> properties = new LinkedHashMap<>();
        if (configuredExtendInfo != null) {
            for (KeyValue property : configuredExtendInfo) {
                if (property != null) {
                    properties.put(canonicalKey(property.getKey()), property.getValue());
                }
            }
        }
        if (StringUtils.isNotBlank(connectInfo.getDatabaseName())) {
            properties.put(DATABASE_PROPERTY, connectInfo.getDatabaseName());
        }
        if (StringUtils.isNotBlank(connectInfo.getSchemaName())) {
            properties.put(SCHEMA_PROPERTY, connectInfo.getSchemaName());
        }
        properties.put(QUERY_RESULT_FORMAT_PROPERTY, QUERY_RESULT_FORMAT_JSON);
        return properties;
    }

    private static String canonicalKey(String key) {
        if (DATABASE_PROPERTY.equalsIgnoreCase(key)) {
            return DATABASE_PROPERTY;
        }
        if (SCHEMA_PROPERTY.equalsIgnoreCase(key)) {
            return SCHEMA_PROPERTY;
        }
        if (QUERY_RESULT_FORMAT_PROPERTY.equalsIgnoreCase(key)) {
            return QUERY_RESULT_FORMAT_PROPERTY;
        }
        return key;
    }

    @Override
    public void connectDatabase(Connection connection, String database) {
        if (StringUtils.isEmpty(database)) {
            return;
        }
        ConnectInfo connectInfo = Chat2DBContext.getConnectInfo();
        if (ObjectUtils.anyNull(connectInfo) || StringUtils.isEmpty(connectInfo.getSchemaName())) {
            try {
                DefaultSQLExecutor.getInstance().execute(connection,
                        String.format(SQL_USE_DATABASE, SnowflakeIdentifierProcessor.escapeIdentifier(database)));
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        } else {
            try {
                DefaultSQLExecutor.getInstance().execute(connection,
                        String.format(SQL_USE_SCHEMA, SnowflakeIdentifierProcessor.escapeIdentifier(database),
                                SnowflakeSqlGuards.requireSnowflakeName(connectInfo.getSchemaName(), "schema name")));
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }
    }

    @Override
    public String dropTable(Connection connection, String databaseName, String schemaName, String tableName) {
        return String.format(SQL_DROP_TABLE, format(tableName));
    }

    public static String format(String tableName) {
        return SnowflakeIdentifierProcessor.INSTANCE.quoteIdentifierAlways(tableName);
    }

}
