package ai.chat2db.community.domain.core.impl.db;

import liquibase.database.core.MySQLDatabase;
import liquibase.diff.DiffResult;
import liquibase.diff.compare.CompareControl;
import liquibase.snapshot.CachedRow;
import liquibase.snapshot.EmptyDatabaseSnapshot;
import liquibase.snapshot.JdbcDatabaseSnapshot;
import liquibase.snapshot.jvm.IndexSnapshotGenerator;
import liquibase.structure.DatabaseObject;
import liquibase.structure.core.Index;
import liquibase.structure.core.Table;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DbDiffServiceImplTest extends IndexSnapshotGenerator {

    @Test
    void preservesQuotedMembersAndDirectionInMixedIndexes(@TempDir Path dir) throws Exception {
        String expression = "cast(json_extract(`attributes`,'$.\"a.b\"') as unsigned)";
        List<CachedRow> rows = List.of(key(1, "COLUMN_NAME", "id"), key(2, "FILTER_CONDITION", expression));
        DiffResult diff = mixedIndex(rows);
        Path xml = dir.resolve("diff.xml");
        new DbDiffServiceImpl().generateChangeLog(diff, xml.toString(), Optional.of(raw -> {
            assertEquals(expression, raw);
            return "(" + raw + ")";
        }));
        String output = Files.readString(xml);
        assertTrue(output.contains("name=\"id\""), output);
        assertTrue(output.contains("$.&quot;a.b&quot;"), output);
        assertEquals(2, output.lines().filter(line -> line.contains("descending=\"true\"")).count(), output);
    }

    @Test
    void refusesToSubstituteAnExpressionThatChangedAfterTheSnapshot(@TempDir Path dir) throws Exception {
        CachedRow key = key(2, "FILTER_CONDITION", "lower(code)");
        DiffResult diff = mixedIndex(List.of(key(1, "COLUMN_NAME", "id"), key));
        key.set("FILTER_CONDITION", "upper(code)");
        DbDiffServiceImpl service = new DbDiffServiceImpl();
        RuntimeException failure = assertThrows(RuntimeException.class, () -> service.generateChangeLog(diff,
                dir.resolve("diff.xml").toString(), Optional.of(raw -> "(" + raw + ")")));
        assertEquals("Index changed during comparison: idx", ExceptionUtils.getRootCause(failure).getMessage());
    }

    private DiffResult mixedIndex(List<CachedRow> rows) throws Exception {
        MySQLDatabase database = new MySQLDatabase();
        database.setDefaultCatalogName("shop");
        JdbcDatabaseSnapshot source = new JdbcDatabaseSnapshot(new DatabaseObject[0], database) {
            @Override
            public CachingDatabaseMetaData getMetaDataFromCache() {
                return new CachingDatabaseMetaData(database, null) {
                    @Override
                    public List<CachedRow> getIndexInfo(String catalog, String schema, String table, String index) {
                        assertEquals("shop", catalog);
                        assertNull(schema);
                        assertEquals("items", table);
                        assertEquals("idx", index);
                        return rows;
                    }
                };
            }
        };
        Index example = new Index("idx").setTable(new Table("shop", null, "items"));
        Index index = (Index) snapshotObject(example, source);
        DiffResult diff = new DiffResult(source, new EmptyDatabaseSnapshot(new MySQLDatabase()), new CompareControl());
        diff.addMissingObject(index);
        return diff;
    }

    private CachedRow key(int position, String field, String value) {
        return new CachedRow(new HashMap<>(Map.of("TABLE_NAME", "items", "INDEX_NAME", "idx", "TYPE", (short) 3,
                "NON_UNIQUE", true, "ASC_OR_DESC", "D", "ORDINAL_POSITION", (short) position, field, value)));
    }
}
