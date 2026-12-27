package ai.chat2db.plugin.h2;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.util.*;
import java.util.stream.Collectors;

import ai.chat2db.plugin.h2.builder.H2SqlBuilder;
import ai.chat2db.spi.IDbMetaData;
import ai.chat2db.spi.ISqlBuilder;
import ai.chat2db.spi.DefaultMetaService;
import ai.chat2db.community.domain.api.model.account.*;
import ai.chat2db.community.domain.api.config.*;
import ai.chat2db.spi.model.datasource.*;
import ai.chat2db.community.domain.api.model.form.*;
import ai.chat2db.community.domain.api.model.metadata.*;
import ai.chat2db.community.domain.api.model.result.*;
import ai.chat2db.community.domain.api.model.sql.*;
import ai.chat2db.spi.model.value.*;
import ai.chat2db.community.domain.api.model.view.*;
import ai.chat2db.plugin.h2.identifier.H2IdentifierProcessor;
import ai.chat2db.spi.DefaultSQLExecutor;
import ai.chat2db.spi.ISQLIdentifierProcessor;
import ai.chat2db.spi.util.SortUtils;
import jakarta.validation.constraints.NotEmpty;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import static ai.chat2db.plugin.h2.constant.H2MetaConstants.*;
@Slf4j
public class H2Meta extends DefaultMetaService implements IDbMetaData {

    @Override
    public ISQLIdentifierProcessor getSQLIdentifierProcessor() {
        return H2IdentifierProcessor.INSTANCE;
    }



    @Override
    public List<Schema> schemas(Connection connection, String databaseName) {
        List<Schema> schemas = DefaultSQLExecutor.getInstance().schemas(connection, databaseName, null);
        return SortUtils.sortSchema(schemas, SYSTEM_SCHEMAS);
    }
    @Override
    public String tableDDL(Connection connection, @NotEmpty String databaseName, String schemaName,
        @NotEmpty String tableName) {
        return getDDL(connection, databaseName, schemaName, tableName);
    }

    private String getDDL(Connection connection, String databaseName, String schemaName, String tableName) {
        try {
            List<String> columnDefinitions = new ArrayList<>();
            try (ResultSet columns = connection.getMetaData().getColumns(databaseName, schemaName, tableName, null)) {
                while (columns.next()) {
                    String columnName = columns.getString("COLUMN_NAME");
                    String columnType = columns.getString("TYPE_NAME");
                    int dataType = columns.getInt("DATA_TYPE");
                    int columnSize = columns.getInt("COLUMN_SIZE");
                    int decimalDigits = columns.getInt("DECIMAL_DIGITS");
                    String remarks = columns.getString("REMARKS");
                    String defaultValue = columns.getString("COLUMN_DEF");
                    String nullable = columns.getInt("NULLABLE") == ResultSetMetaData.columnNullable ? "NULL" : "NOT NULL";
                    StringBuilder columnDefinition = new StringBuilder();
                    columnDefinition.append(H2IdentifierProcessor.INSTANCE.quoteIdentifierAlways(columnName)).append(" ")
                        .append(H2SqlGuards.renderMetadataType(columnType, dataType, columnSize, decimalDigits));
                    columnDefinition.append(" ").append(nullable);
                    if (defaultValue != null) {
                        columnDefinition.append(" DEFAULT ").append(H2SqlGuards.escapeColumnDefault(defaultValue));
                    }
                    if (remarks != null) {
                        columnDefinition.append(SQL_COMMENT).append(getSQLIdentifierProcessor().escapeString(remarks)).append("'");
                    }
                    columnDefinitions.add(columnDefinition.toString());
                }
            }

            String table = H2IdentifierProcessor.INSTANCE.quoteIdentifierAlways(tableName);
            String indexes = buildKeyDdl(connection, databaseName, schemaName, tableName);
            return SQL_CREATE_TABLE + table + " (\n" + String.join(",\n", columnDefinitions) + "\n);\n" + indexes;
        } catch (Exception e) {
            log.error("Failed to get table DDL", e);
        }
        return "";
    }



    @Override
    public Function function(Connection connection, @NotEmpty String databaseName, String schemaName,
        String functionName) {

        String sql = String.format(ROUTINES_SQL, "FUNCTION", getSQLIdentifierProcessor().escapeString(databaseName),
            getSQLIdentifierProcessor().escapeString(functionName));
        return DefaultSQLExecutor.getInstance().execute(connection, sql, resultSet -> {
            Function function = new Function();
            function.setDatabaseName(databaseName);
            function.setSchemaName(schemaName);
            function.setFunctionName(functionName);
            if (resultSet.next()) {
                function.setSpecificName(resultSet.getString("SPECIFIC_NAME"));
                function.setFunctionBody(resultSet.getString("ROUTINE_DEFINITION"));
            }

            return function;
        });

    }





    @Override
    public List<Trigger> triggers(Connection connection, String databaseName, String schemaName) {
        List<Trigger> triggers = new ArrayList<>();
        String sql = String.format(TRIGGER_SQL_LIST, getSQLIdentifierProcessor().escapeString(databaseName),
            getSQLIdentifierProcessor().escapeString(schemaName));
        return DefaultSQLExecutor.getInstance().execute(connection, sql, resultSet -> {
            while (resultSet.next()) {
                Trigger trigger = new Trigger();
                trigger.setTriggerName(resultSet.getString("TRIGGER_NAME"));
                trigger.setSchemaName(schemaName);
                trigger.setDatabaseName(databaseName);
                triggers.add(trigger);
            }
            return triggers;
        });
    }

    @Override
    public Trigger trigger(Connection connection, @NotEmpty String databaseName, String schemaName,
        String triggerName) {

        String sql = String.format(TRIGGER_SQL, getSQLIdentifierProcessor().escapeString(databaseName),
            getSQLIdentifierProcessor().escapeString(triggerName));
        return DefaultSQLExecutor.getInstance().execute(connection, sql, resultSet -> {
            Trigger trigger = new Trigger();
            trigger.setDatabaseName(databaseName);
            trigger.setSchemaName(schemaName);
            trigger.setTriggerName(triggerName);
            if (resultSet.next()) {
                trigger.setTriggerBody(resultSet.getString("JAVA_CLASS"));
            }
            return trigger;
        });
    }

    @Override
    public Procedure procedure(Connection connection, @NotEmpty String databaseName, String schemaName,
        String procedureName) {
        String sql = String.format(ROUTINES_SQL, "PROCEDURE", getSQLIdentifierProcessor().escapeString(databaseName),
            getSQLIdentifierProcessor().escapeString(procedureName));
        return DefaultSQLExecutor.getInstance().execute(connection, sql, resultSet -> {
            Procedure procedure = new Procedure();
            procedure.setDatabaseName(databaseName);
            procedure.setSchemaName(schemaName);
            procedure.setProcedureName(procedureName);
            if (resultSet.next()) {
                procedure.setSpecificName(resultSet.getString("SPECIFIC_NAME"));
                procedure.setProcedureBody(resultSet.getString("ROUTINE_DEFINITION"));
            }
            return procedure;
        });
    }



    @Override
    public Table view(Connection connection, String databaseName, String schemaName, String viewName) {
        String sql = String.format(VIEW_SQL, getSQLIdentifierProcessor().escapeString(databaseName),
            getSQLIdentifierProcessor().escapeString(schemaName), getSQLIdentifierProcessor().escapeString(viewName));
        return DefaultSQLExecutor.getInstance().execute(connection, sql, resultSet -> {
            Table table = new Table();
            table.setDatabaseName(databaseName);
            table.setSchemaName(schemaName);
            table.setName(viewName);
            if (resultSet.next()) {
                table.setDdl(resultSet.getString("VIEW_DEFINITION"));
            }
            return table;
        });
    }
    @Override
    public ISqlBuilder getSqlBuilder() {
        return new H2SqlBuilder();
    }


    @Override
    public String getMetaDataName(String... names) {
        return Arrays.stream(names).filter(name -> StringUtils.isNotBlank(name)).map(H2IdentifierProcessor.INSTANCE::quoteIdentifierAlways).collect(Collectors.joining("."));
    }

    @Override
    public List<String> getSystemSchemas() {
        return SYSTEM_SCHEMAS;
    }

    private static final class Index {
        final Map<String, String> columns = new LinkedHashMap<>();
        final StringJoiner included = new StringJoiner(", ");
        final Map<String, StringJoiner> constraints = new LinkedHashMap<>();
        boolean unique;
        boolean generated;
        String primaryKey;
        String nulls = "";
    }

    private String buildKeyDdl(Connection connection, String database, String schema, String table)
        throws java.sql.SQLException {
        var identifiers = H2IdentifierProcessor.INSTANCE;
        Map<String, Index> indexes = new LinkedHashMap<>();
        String owner = StringUtils.isEmpty(schema) ? connection.getSchema() : schema;
        try (ResultSet rows = connection.getMetaData().getIndexInfo(database, owner, table, false, false)) {
            while (rows.next()) {
                String name = rows.getString("INDEX_NAME");
                if (name == null) {
                    continue;
                }
                Index index = indexes.computeIfAbsent(name, ignored -> new Index());
                String column = rows.getString("COLUMN_NAME");
                String part = identifiers.quoteIdentifierAlways(column)
                    + ("D".equals(rows.getString("ASC_OR_DESC")) ? SQL_DESC : "");
                // H2 reports INCLUDE columns as non-unique rows after the unique key parts.
                boolean unique = Boolean.FALSE.equals(rows.getObject("NON_UNIQUE"));
                if (index.unique && !unique) {
                    index.included.add(part);
                } else {
                    index.unique = unique;
                    index.columns.put(column, part);
                }
            }
        }
        if (indexes.values().stream().anyMatch(index -> index.unique)) {
            readKeyConstraints(connection, owner, table, indexes);
        }

        String target = identifiers.quoteIdentifierAlways(table);
        // Restore constraints before independent same-column indexes can be picked up by UNIQUE.
        // Reserve all explicit names before H2 chooses its own primary index name.
        StringJoiner ddl = new StringJoiner("\n");
        StringJoiner standalone = new StringJoiner("\n");
        StringJoiner primary = new StringJoiner("\n");
        indexes.forEach((name, index) -> {
            String quotedName = identifiers.quoteIdentifierAlways(name);
            if (index.primaryKey == null) {
                String columns = String.join(", ", index.columns.values());
                String include = index.included.length() == 0 ? "" : String.format(SQL_INCLUDE, index.included);
                StringJoiner output = index.constraints.isEmpty() ? standalone : ddl;
                output.add(index.unique
                    ? String.format(SQL_CREATE_UNIQUE_INDEX, index.nulls, quotedName, target, columns, include)
                    : String.format(SQL_CREATE_INDEX, quotedName, target, columns));
            }
            index.constraints.forEach((key, parts) -> {
                // INDEX transfers ownership to the constraint. Do not transfer user-created indexes.
                String backing = index.generated && !key.equals(index.primaryKey) ? SQL_INDEX + quotedName : "";
                StringJoiner output = index.primaryKey == null ? ddl : primary;
                output.add(String.format(SQL_ADD_CONSTRAINT, target, key, parts, backing));
            });
        });
        return ddl.merge(standalone).merge(primary).toString();
    }

    // A constraint's name and column order can differ from those of its backing index.
    // Multiple constraints can also share the same index.
    private void readKeyConstraints(Connection connection, String schema, String table, Map<String, Index> indexes)
        throws java.sql.SQLException {
        Set<String> fields = new HashSet<>();
        try (var probe = connection.createStatement(); var rows = probe.executeQuery(INDEX_METADATA_SQL)) {
            var metadata = rows.getMetaData();
            for (int i = 1; i <= metadata.getColumnCount(); i++) {
                fields.add(metadata.getColumnName(i).toUpperCase(Locale.ROOT));
            }
        }
        String sql = fields.contains("CONSTRAINT_NAME") ? LEGACY_KEY_CONSTRAINTS_SQL : KEY_CONSTRAINTS_SQL;
        try (var statement = connection.prepareStatement(sql)) {
            statement.setString(1, schema);
            statement.setString(2, table);
            try (ResultSet keys = statement.executeQuery()) {
                while (keys.next()) {
                    Index index = indexes.get(keys.getString("INDEX_NAME"));
                    if (index == null || !index.unique) {
                        continue;
                    }
                    if (fields.contains("NULLS_DISTINCT")) {
                        index.nulls = switch (Objects.toString(keys.getString("NULLS_DISTINCT"), "")) {
                            case "YES" -> SQL_NULLS_DISTINCT;
                            case "NO" -> SQL_NULLS_NOT_DISTINCT;
                            case "ALL" -> SQL_NULLS_ALL_DISTINCT;
                            default -> "";
                        };
                    }
                    if (keys.getString("CONSTRAINT_NAME") == null) {
                        continue;
                    }
                    index.generated = keys.getBoolean("IS_GENERATED");
                    String name = H2IdentifierProcessor.INSTANCE.quoteIdentifierAlways(keys.getString("CONSTRAINT_NAME"));
                    boolean primary = "PRIMARY KEY".equals(keys.getString("CONSTRAINT_TYPE"));
                    String key = String.format(primary ? SQL_PRIMARY_KEY : SQL_UNIQUE_KEY, name)
                        + (primary ? "" : index.nulls);
                    if (primary) {
                        index.primaryKey = key;
                    }
                    index.constraints.computeIfAbsent(key, ignored -> new StringJoiner(", "))
                        .add(Objects.requireNonNull(index.columns.get(keys.getString("COLUMN_NAME"))));
                }
            }
        }
    }
}
