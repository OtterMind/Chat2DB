package ai.chat2db.community.start.test.sql;

import ai.chat2db.community.domain.api.enums.parser.DatabaseTypeEnum;
import ai.chat2db.community.domain.api.model.task.ImportTaskSpec;
import ai.chat2db.community.domain.api.model.task.SqlImportOptions;
import ai.chat2db.community.domain.api.service.task.TaskExecutionContext;
import ai.chat2db.community.domain.core.impl.task.imports.sql.SQLImporter;
import ai.chat2db.spi.model.datasource.ConnectInfo;
import ai.chat2db.spi.sql.Chat2DBContext;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BigQuerySqlImportTest {
    @ParameterizedTest
    @ValueSource(strings = {"UTF-8", "UTF-16LE"})
    void importsWholeBigQueryBlocksAndPreservesStatementOrder(String encoding, @TempDir Path dir) throws Exception {
        String block = """
                BEGIN
                  IF TRUE THEN
                    SELECT CASE WHEN TRUE THEN IF(TRUE, '''café;value''', 'other') ELSE '' END;
                    SELECT CASE WHEN TRUE THEN CASE WHEN FALSE THEN 1 ELSE 2 END ELSE 0 END;
                  END IF;
                END
                """.strip();
        String next = "SELECT 3";
        Charset charset = Charset.forName(encoding);
        Path file = Files.writeString(dir.resolve("script.sql"), block + ";\n" + next + ";", charset);
        var spec = ImportTaskSpec.builder().sourceFile(file.toString());
        if (!charset.equals(StandardCharsets.UTF_8)) {
            SqlImportOptions options = new SqlImportOptions();
            options.setEncoding(encoding);
            spec.sqlImportOptions(options);
        }

        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        ConnectInfo info = new ConnectInfo();
        info.setDbType(DatabaseTypeEnum.BIGQUERY.name());
        info.setConnection(connection);
        Chat2DBContext.putContext(info);
        try {
            new SQLImporter().run(spec.build(), mock(TaskExecutionContext.class));
            ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
            verify(connection, times(2)).prepareStatement(sql.capture());
            assertEquals(List.of(block, next), sql.getAllValues());
            verify(statement, times(2)).execute();
        } finally {
            Chat2DBContext.removeContext();
        }
    }
}
