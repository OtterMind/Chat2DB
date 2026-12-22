package ai.chat2db.community.domain.core.impl.ncx;

import ai.chat2db.community.domain.api.model.ncx.NcxImportResponse;
import ai.chat2db.community.domain.api.model.storage.WorkspaceDataSource;
import ai.chat2db.community.domain.api.service.storage.IWorkspaceStorageFacade;
import ai.chat2db.community.domain.core.impl.ncx.dbeaver.DefaultValueEncryptor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class TaskNcxImportServiceDbpTest {

    @TempDir
    Path tempDir;

    private static final String META_XML = "<archive><projects><project name=\"proj\">"
            + "<resource name=\".dbeaver\">"
            + "<resource name=\"data-sources.json\"/>"
            + "<resource name=\"credentials-config.json\"/>"
            + "</resource></project></projects></archive>";

    private static final String DATA_SOURCES = "{\"connections\":{"
            + "\"c1\":{\"provider\":\"mysql\",\"driver\":\"mysql8\",\"name\":\"first\","
            + "\"configuration\":{\"host\":\"h1\",\"port\":\"3306\",\"url\":\"jdbc:mysql://h1:3306/db\"}},"
            + "\"c2\":{\"provider\":\"postgresql\",\"driver\":\"pg\",\"name\":\"second\","
            + "\"configuration\":{\"host\":\"h2\",\"port\":\"5432\",\"url\":\"jdbc:postgresql://h2:5432/db\"}}"
            + "}}";

    @Test
    void importsConnectionsWithoutPasswordsWhenCredentialsUseAnotherKey() throws Exception {
        byte[] credentials = new DefaultValueEncryptor(
                DefaultValueEncryptor.makeSecretKeyFromPassword("a-master-password"))
                .encryptValue("{\"c1\":{\"#connection\":{\"user\":\"u1\",\"password\":\"p1\"}}}"
                        .getBytes(StandardCharsets.UTF_8));
        List<WorkspaceDataSource> captured = new ArrayList<>();
        TaskNcxImportServiceImpl service = new TaskNcxImportServiceImpl(storageFacade(captured));
        File dbp = buildDbp(credentials);

        NcxImportResponse response = service.dbpUploadFile(dbp);

        assertEquals(2, response.getCount());
        assertEquals(2, captured.size());
        assertNull(captured.get(0).getPassword());
        assertNull(captured.get(1).getPassword());
    }

    @Test
    void importsConnectionMissingFromCredentialsFile() throws Exception {
        // credentials decrypt with the local key but only hold an entry for c1
        byte[] credentials = new DefaultValueEncryptor(DefaultValueEncryptor.getLocalSecretKey())
                .encryptValue("{\"c1\":{\"#connection\":{\"user\":\"u1\",\"password\":\"p1\"}}}"
                        .getBytes(StandardCharsets.UTF_8));
        List<WorkspaceDataSource> captured = new ArrayList<>();
        TaskNcxImportServiceImpl service = new TaskNcxImportServiceImpl(storageFacade(captured));
        File dbp = buildDbp(credentials);

        NcxImportResponse response = service.dbpUploadFile(dbp);

        assertEquals(2, response.getCount());
        assertEquals(2, captured.size());
        assertEquals("p1", captured.get(0).getPassword());
        assertNull(captured.get(1).getPassword());
    }

    private File buildDbp(byte[] credentials) throws Exception {
        Path dbp = tempDir.resolve("test.dbp");
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(dbp.toFile()))) {
            add(zip, "meta.xml", META_XML.getBytes(StandardCharsets.UTF_8));
            zip.putNextEntry(new ZipEntry("projects/proj/.dbeaver/"));
            zip.closeEntry();
            add(zip, "projects/proj/.dbeaver/data-sources.json", DATA_SOURCES.getBytes(StandardCharsets.UTF_8));
            add(zip, "projects/proj/.dbeaver/credentials-config.json", credentials);
        }
        return dbp.toFile();
    }

    private static void add(ZipOutputStream zip, String name, byte[] data) throws Exception {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(data);
        zip.closeEntry();
    }

    private static IWorkspaceStorageFacade storageFacade(List<WorkspaceDataSource> captured) {
        return (IWorkspaceStorageFacade) Proxy.newProxyInstance(
                IWorkspaceStorageFacade.class.getClassLoader(),
                new Class<?>[]{IWorkspaceStorageFacade.class},
                (proxy, method, args) -> {
                    if ("createDataSource".equals(method.getName())) {
                        captured.add((WorkspaceDataSource) args[0]);
                        return 1L;
                    }
                    return null;
                });
    }
}
