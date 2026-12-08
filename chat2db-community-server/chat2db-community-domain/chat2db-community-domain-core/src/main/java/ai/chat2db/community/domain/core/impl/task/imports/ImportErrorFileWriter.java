package ai.chat2db.community.domain.core.impl.task.imports;

import ai.chat2db.community.domain.core.impl.task.export.csv.CsvWriter;

import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.util.List;

public final class ImportErrorFileWriter implements Closeable {

    public static final String FILE_NAME = "error-rows.csv";

    private static final List<String> HEADER = List.of("rowNumber", "reason", "content");

    private final CsvWriter writer;

    public ImportErrorFileWriter(OutputStream outputStream) throws IOException {
        this.writer = new CsvWriter(outputStream);
        this.writer.writeHeader(HEADER, true);
    }

    public void writeFailure(long rowNumber, String reason, List<Object> values) throws IOException {
        writer.writeRow(List.of(Long.toString(rowNumber), reason == null ? "" : reason, content(values)));
    }

    public void flush() throws IOException {
        writer.flush();
    }

    @Override
    public void close() throws IOException {
        writer.close();
    }

    private static String content(List<Object> values) {
        if (values == null || values.isEmpty()) {
            return "";
        }
        StringBuilder content = new StringBuilder();
        for (int index = 0; index < values.size(); index++) {
            if (index > 0) {
                content.append('|');
            }
            Object value = values.get(index);
            content.append(value == null ? "<null>" : value);
        }
        return content.toString();
    }
}