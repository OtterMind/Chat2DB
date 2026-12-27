package ai.chat2db.plugin.snowflake.builder;

import ai.chat2db.community.domain.api.config.TableBuilderConfig;
import ai.chat2db.community.domain.api.enums.plugin.EditStatusEnum;
import ai.chat2db.community.domain.api.model.metadata.Table;
import ai.chat2db.community.domain.api.model.metadata.TableColumn;
import ai.chat2db.community.domain.api.model.metadata.TableIndex;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SnowflakeSqlBuilderTest {

    private final SnowflakeSqlBuilder builder = new SnowflakeSqlBuilder();

    @Test
    void buildCreateTableRejectsUnknownColumnTypeWithoutDroppingColumn() {
        Table table = tableWithColumn("UNKNOWN_TYPE");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> builder.buildCreateTable(table, new TableBuilderConfig()));

        assertTrue(error.getMessage().contains("UNKNOWN_TYPE"));
    }

    @Test
    void buildCreateTableRejectsUnknownIndexTypeWithoutDroppingIndex() {
        Table table = tableWithColumn("VARCHAR");
        TableIndex index = new TableIndex();
        index.setName("idx_users_name");
        index.setType("UNKNOWN_INDEX");
        table.setIndexList(Collections.singletonList(index));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> builder.buildCreateTable(table, new TableBuilderConfig()));

        assertTrue(error.getMessage().contains("UNKNOWN_INDEX"));
    }

    @Test
    void buildAlterTableDoesNotAlterEqualBoxedIncrementValues() {
        Table oldTable = tableWithColumn("VARCHAR");
        Table newTable = tableWithColumn("VARCHAR");
        oldTable.setIncrementValue(Long.valueOf(1000));
        newTable.setIncrementValue(Long.valueOf(1000));

        String sql = builder.buildAlterTable(oldTable, newTable);

        assertFalse(sql.contains("AUTOINCREMENT"));
    }

    @Test
    void buildCreateTableQuotesSchemaAndTableWithEmbeddedDelimiters() {
        Table table = tableWithColumn("VARCHAR");
        table.setSchemaName("Sales\"Ops");
        table.setName("Order\"Items");

        String sql = builder.buildCreateTable(table, new TableBuilderConfig());

        assertTrue(sql.startsWith("CREATE TABLE \"Sales\"\"Ops\".\"Order\"\"Items\" (\n"), sql);
    }

    @Test
    void buildAlterTableQuotesDroppedColumnWithEmbeddedDelimiter() {
        Table oldTable = tableWithColumn("VARCHAR");
        Table newTable = tableWithColumn("VARCHAR");
        TableColumn droppedColumn = newTable.getColumnList().get(0);
        droppedColumn.setName("Mixed\"Case");
        droppedColumn.setEditStatus(EditStatusEnum.DELETE.name());

        String sql = builder.buildAlterTable(oldTable, newTable);

        assertEquals("ALTER TABLE \"users\"\n\tDROP COLUMN \"Mixed\"\"Case\";", sql);
    }

    @Test
    void buildAlterTableUsesSnowflakeRenameSyntaxAndQuotesBothNames() {
        Table oldTable = tableWithColumn("VARCHAR");
        Table newTable = tableWithColumn("VARCHAR");
        TableColumn renamedColumn = newTable.getColumnList().get(0);
        renamedColumn.setOldName("Old\"Name");
        renamedColumn.setName("New\"Name");
        renamedColumn.setEditStatus(EditStatusEnum.MODIFY.name());

        String sql = builder.buildAlterTable(oldTable, newTable);

        assertEquals("ALTER TABLE \"users\"\n\tRENAME COLUMN \"Old\"\"Name\" TO \"New\"\"Name\";", sql);
    }

    @Test
    void tableRenameCannotRedirectLaterChangesToAnExistingTable() {
        Table before = tableWithColumn("VARCHAR");
        Table after = tableWithColumn("VARCHAR");
        after.setName("USERS");
        after.getColumnList().get(0).setEditStatus(EditStatusEnum.DELETE.name());

        assertThrows(IllegalArgumentException.class, () -> builder.buildAlterTable(before, after));
    }

    @Test
    void tableRenameMustAlsoBeSeparateFromCommentChanges() {
        Table before = tableWithColumn("VARCHAR");
        Table after = tableWithColumn("VARCHAR");
        before.setComment("sales");
        after.setName("customers");
        after.setComment("Sales");

        assertThrows(IllegalArgumentException.class, () -> builder.buildAlterTable(before, after));
    }

    @Test
    void tableRenameAlonePreservesCaseAndQuotesBothNames() {
        Table before = tableWithColumn("VARCHAR");
        Table after = tableWithColumn("VARCHAR");
        before.setName("Sales\"Data");
        after.setName("SALES\"DATA");

        assertEquals("ALTER TABLE \"Sales\"\"Data\"\nRENAME TO \"SALES\"\"DATA\";",
                builder.buildAlterTable(before, after));
    }

    @Test
    void preservesCaseOnlyColumnRenamesIncludingEmbeddedQuotes() {
        Table oldTable = tableWithColumn("VARCHAR");
        Table newTable = tableWithColumn("VARCHAR");
        TableColumn original = oldTable.getColumnList().get(0);
        original.setName("Order\"Id");
        TableColumn renamed = newTable.getColumnList().get(0);
        renamed.setOldName(original.getName());
        renamed.setOldColumn(original);
        renamed.setName("order\"ID");
        renamed.setEditStatus(EditStatusEnum.MODIFY.name());

        assertEquals("ALTER TABLE \"users\"\n\tRENAME COLUMN \"Order\"\"Id\" TO \"order\"\"ID\";",
                builder.buildAlterTable(oldTable, newTable));
    }

    @Test
    void keepsAPropertyEditWhenOldNameIsOmitted() {
        Table oldTable = tableWithColumn("VARCHAR");
        Table newTable = tableWithColumn("VARCHAR");
        TableColumn original = oldTable.getColumnList().get(0);
        original.setNullable(0);
        TableColumn edited = newTable.getColumnList().get(0);
        edited.setOldColumn(original);
        edited.setNullable(1);
        edited.setEditStatus(EditStatusEnum.MODIFY.name());

        String sql = builder.buildAlterTable(oldTable, newTable);
        assertTrue(sql.contains("MODIFY COLUMN \"name\""), sql);
        assertTrue(sql.contains("DROP NOT NULL"), sql);
        assertFalse(sql.contains("RENAME COLUMN"), sql);
    }

    @Test
    void separatesAColumnRenameFromOtherAlterActions() {
        Table oldTable = tableWithColumn("VARCHAR");
        Table newTable = tableWithColumn("VARCHAR");
        TableColumn renamed = newTable.getColumnList().get(0);
        renamed.setOldName("name");
        renamed.setName("Name");
        renamed.setOldColumn(oldTable.getColumnList().get(0));
        renamed.setEditStatus(EditStatusEnum.MODIFY.name());
        TableColumn dropped = new TableColumn();
        dropped.setColumnType("INT");
        dropped.setName("old");
        dropped.setEditStatus(EditStatusEnum.DELETE.name());
        newTable.setColumnList(List.of(renamed, dropped));

        assertEquals("ALTER TABLE \"users\"\n\tRENAME COLUMN \"name\" TO \"Name\";\n"
                        + "ALTER TABLE \"users\"\n\tDROP COLUMN \"old\";",
                builder.buildAlterTable(oldTable, newTable));
    }

    @Test
    void rejectsARenameThatWouldSilentlyDiscardAPropertyChange() {
        Table oldTable = tableWithColumn("VARCHAR");
        Table newTable = tableWithColumn("VARCHAR");
        TableColumn original = oldTable.getColumnList().get(0);
        original.setNullable(0);
        TableColumn renamed = newTable.getColumnList().get(0);
        renamed.setOldColumn(original);
        renamed.setOldName(original.getName());
        renamed.setName("Name");
        renamed.setEditStatus(EditStatusEnum.MODIFY.name());
        renamed.setNullable(1);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> builder.buildAlterTable(oldTable, newTable));
        assertTrue(error.getMessage().contains("separately"));
    }

    @Test
    void rejectsARenameThatWouldDiscardAnEditorCharsetChange() {
        Table before = tableWithColumn("VARCHAR");
        Table after = tableWithColumn("VARCHAR");
        TableColumn edited = after.getColumnList().get(0);
        edited.setOldColumn(before.getColumnList().get(0));
        edited.setName("Name");
        edited.setCharSetName("utf8");
        edited.setEditStatus(EditStatusEnum.MODIFY.name());

        assertThrows(IllegalArgumentException.class, () -> builder.buildAlterTable(before, after));
    }

    @Test
    void renameDoesNotRequireFormattingTheJdbcColumnType() {
        Table before = tableWithColumn("TIMESTAMP_NTZ");
        Table after = tableWithColumn("TIMESTAMP_NTZ");
        TableColumn edited = after.getColumnList().get(0);
        edited.setOldColumn(before.getColumnList().get(0));
        edited.setName("Name");
        edited.setEditStatus(EditStatusEnum.MODIFY.name());

        assertEquals("ALTER TABLE \"users\"\n\tRENAME COLUMN \"name\" TO \"Name\";",
                builder.buildAlterTable(before, after));
    }

    @Test
    void rejectsAConcurrentPrimaryKeyChangeEvenWhenNullableIsUnchanged() {
        Table before = tableWithColumn("INT");
        Table after = tableWithColumn("INT");
        TableColumn edited = after.getColumnList().get(0);
        edited.setOldColumn(before.getColumnList().get(0));
        edited.setName("Name");
        edited.setPrimaryKey(true);
        edited.setEditStatus(EditStatusEnum.MODIFY.name());

        assertThrows(IllegalArgumentException.class, () -> builder.buildAlterTable(before, after));
    }

    @Test
    void deletingAnEditedColumnUsesItsOriginalIdentifierInAMixedAlter() {
        Table before = tableWithColumn("VARCHAR");
        Table after = tableWithColumn("VARCHAR");
        TableColumn renamed = after.getColumnList().get(0);
        renamed.setOldName("name");
        renamed.setName("Name");
        renamed.setEditStatus(EditStatusEnum.MODIFY.name());
        TableColumn original = TableColumn.builder().name("old\"column").columnType("VARCHAR").build();
        TableColumn kept = TableColumn.builder().name("keep").columnType("VARCHAR").build();
        before.setColumnList(List.of(before.getColumnList().get(0), original, kept));

        TableColumn deleted = TableColumn.builder().oldColumn(original).oldName(original.getName())
                .name("keep").columnType("VARCHAR").editStatus(EditStatusEnum.DELETE.name()).build();
        after.setColumnList(List.of(renamed, deleted, kept));

        String expected = "ALTER TABLE \"users\"\n\tRENAME COLUMN \"name\" TO \"Name\";\n"
                + "ALTER TABLE \"users\"\n\tDROP COLUMN \"old\"\"column\";";
        assertEquals(expected, builder.buildAlterTable(before, after));
        deleted.setOldColumn(null);
        assertEquals(expected, builder.buildAlterTable(before, after));
        deleted.setName("");
        assertEquals(expected, builder.buildAlterTable(before, after));
    }

    @Test
    void doesNotSubstituteDraftNameForAQuotedSpaceOrAnEmptyOriginal() {
        Table before = tableWithColumn("INT");
        Table after = tableWithColumn("INT");
        TableColumn original = before.getColumnList().get(0);
        original.setName(" ");
        TableColumn deleted = after.getColumnList().get(0);
        deleted.setOldColumn(original);
        deleted.setName("keep");
        deleted.setEditStatus(EditStatusEnum.DELETE.name());

        assertEquals("ALTER TABLE \"users\"\n\tDROP COLUMN \" \";", builder.buildAlterTable(before, after));
        original.setName("");
        assertThrows(IllegalArgumentException.class, () -> builder.buildAlterTable(before, after));
    }

    @Test
    void onlyAcceptsAWhitespaceRenameSourceBackedByMetadata() {
        Table before = tableWithColumn("INT");
        Table after = tableWithColumn("INT");
        TableColumn edited = after.getColumnList().get(0);
        edited.setName("new");
        edited.setOldName(" ");
        edited.setEditStatus(EditStatusEnum.MODIFY.name());
        assertThrows(IllegalArgumentException.class, () -> builder.buildAlterTable(before, after));

        TableColumn original = before.getColumnList().get(0);
        original.setName(" ");
        edited.setOldColumn(original);
        assertEquals("ALTER TABLE \"users\"\n\tRENAME COLUMN \" \" TO \"new\";", builder.buildAlterTable(before, after));
    }

    private Table tableWithColumn(String columnType) {
        TableColumn column = new TableColumn();
        column.setName("name");
        column.setColumnType(columnType);

        Table table = new Table();
        table.setName("users");
        table.setColumnList(Collections.singletonList(column));
        table.setIndexList(Collections.emptyList());
        return table;
    }
}
