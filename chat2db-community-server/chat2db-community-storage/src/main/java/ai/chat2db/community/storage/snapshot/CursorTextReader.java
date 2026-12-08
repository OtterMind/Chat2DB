package ai.chat2db.community.storage.snapshot;

import ai.chat2db.community.tools.exception.BusinessException;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.sql.Clob;
import java.sql.SQLException;
import java.util.Arrays;

@Slf4j
final class CursorTextReader {

    private static final int COPY_BUFFER_BYTES = 8192;

    private static final int UTF8_MAX_BYTES_PER_CHARACTER = 4;

    private final Clob clob;
    private byte[] buffer = new byte[COPY_BUFFER_BYTES];
    private int start;
    private int end;
    private long windowStart;
    private Reader reader;
    private char pendingHighSurrogate;
    private boolean complete;

    CursorTextReader(Clob clob) {
        this.clob = clob;
    }

    record SliceResult(byte[] bytes, long nextOffset, long knownSizeBytes, boolean complete) {
    }

    synchronized SliceResult slice(long offset, int limit) {
        long wanted = Math.max(0L, offset);
        if (wanted < windowStart) {
            restart();
        }
        long targetBytes = wanted > Long.MAX_VALUE - limit - UTF8_MAX_BYTES_PER_CHARACTER
                ? Long.MAX_VALUE
                : wanted + limit + UTF8_MAX_BYTES_PER_CHARACTER;
        fillTo(wanted, targetBytes);
        discardBefore(wanted);
        int from = (int) Math.min(available(), Math.max(0L, wanted - windowStart));
        int to = Math.min(available(), from + limit);
        while (to > from && to < available() && (buffer[start + to] & 0xC0) == 0x80) {
            to--;
        }
        byte[] slice = Arrays.copyOfRange(buffer, start + from, start + to);
        discardBefore(windowStart + to);
        long knownSize = knownSizeBytes();
        long nextOffset = wanted + slice.length;
        return new SliceResult(slice, nextOffset, knownSize, complete);
    }

    synchronized boolean isComplete() {
        return complete;
    }

    synchronized long knownSizeBytes() {
        return windowStart + available();
    }

    synchronized int bufferCapacity() {
        return buffer.length;
    }

    private int available() {
        return end - start;
    }

    private void discardBefore(long offset) {
        long droppable = offset - windowStart;
        if (droppable <= 0) {
            return;
        }
        int drop = (int) Math.min(droppable, available());
        if (drop <= 0) {
            return;
        }
        start += drop;
        windowStart += drop;
        if (start == end) {
            start = 0;
            end = 0;
        } else if (start >= buffer.length / 2) {
            compact();
        }
    }

    private void compact() {
        if (start == 0) {
            return;
        }
        int available = available();
        System.arraycopy(buffer, start, buffer, 0, available);
        start = 0;
        end = available;
    }

    private void restart() {
        closeReader();
        reader = null;
        buffer = new byte[COPY_BUFFER_BYTES];
        start = 0;
        end = 0;
        windowStart = 0L;
        pendingHighSurrogate = 0;
        complete = false;
    }

    private void closeReader() {
        if (reader == null) {
            return;
        }
        try {
            reader.close();
        } catch (IOException e) {
            log.warn("Failed to close the cursor stream of a leased value: {}", e.getMessage());
        }
    }

    private void fillTo(long discardOffset, long targetBytes) {
        discardBefore(discardOffset);
        if (complete || knownSizeBytes() >= targetBytes) {
            return;
        }
        try {
            if (reader == null) {
                reader = clob.getCharacterStream();
            }
            char[] characters = new char[COPY_BUFFER_BYTES];
            while (knownSizeBytes() < targetBytes) {
                int read = reader.read(characters);
                if (read < 0) {
                    if (pendingHighSurrogate != 0) {
                        appendCharacters(String.valueOf(pendingHighSurrogate));
                        pendingHighSurrogate = 0;
                    }
                    discardBefore(discardOffset);
                    complete = true;
                    return;
                }
                if (read > 0) {
                    append(characters, read);
                    discardBefore(discardOffset);
                }
            }
        } catch (IOException | SQLException e) {
            throw new BusinessException("largeCellValue.snapshotReadFailed", new Object[]{"leased value"}, e);
        }
    }

    private void append(char[] characters, int length) {
        String text = new String(characters, 0, length);
        if (pendingHighSurrogate != 0) {
            text = pendingHighSurrogate + text;
            pendingHighSurrogate = 0;
        }
        if (!text.isEmpty() && Character.isHighSurrogate(text.charAt(text.length() - 1))) {
            pendingHighSurrogate = text.charAt(text.length() - 1);
            text = text.substring(0, text.length() - 1);
        }
        appendCharacters(text);
    }

    private void appendCharacters(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length == 0) {
            return;
        }
        makeRoomFor(bytes.length);
        System.arraycopy(bytes, 0, buffer, end, bytes.length);
        end += bytes.length;
    }

    private void makeRoomFor(int length) {
        if (end + length <= buffer.length) {
            return;
        }
        compact();
        if (end + length > buffer.length) {
            buffer = Arrays.copyOf(buffer, Math.max(buffer.length * 2, end + length));
        }
    }
}
