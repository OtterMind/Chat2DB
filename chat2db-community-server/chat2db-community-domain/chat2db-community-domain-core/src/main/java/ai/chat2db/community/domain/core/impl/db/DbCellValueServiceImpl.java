package ai.chat2db.community.domain.core.impl.db;

import ai.chat2db.community.domain.api.enums.value.BinaryContentTypeEnum;
import ai.chat2db.community.domain.api.enums.value.CellValueFormatEnum;
import ai.chat2db.community.domain.api.enums.value.LargeValueTypeEnum;
import ai.chat2db.community.domain.api.model.db.CellValueChunk;
import ai.chat2db.community.domain.api.model.db.CellValueDownload;
import ai.chat2db.community.domain.api.model.db.LargeValueReference;
import ai.chat2db.community.domain.api.model.result.snapshot.SnapshotReadChunk;
import ai.chat2db.community.domain.api.service.result.IResultSnapshotStore;
import ai.chat2db.community.domain.api.model.request.db.DbCellValueChunkReadRequest;
import ai.chat2db.community.domain.api.service.db.IDbCellValueService;
import ai.chat2db.community.tools.exception.BusinessException;
import com.google.common.io.BaseEncoding;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class DbCellValueServiceImpl implements IDbCellValueService {

    private final ObjectProvider<IResultSnapshotStore> snapshotStoreProvider;

    private final Map<String, CharacterReadState> characterReadStates = new ConcurrentHashMap<>();

    public DbCellValueServiceImpl() {
        this(null);
    }

    @Autowired
    public DbCellValueServiceImpl(ObjectProvider<IResultSnapshotStore> snapshotStoreProvider) {
        this.snapshotStoreProvider = snapshotStoreProvider;
    }

    private IResultSnapshotStore snapshotStore() {
        return snapshotStoreProvider == null ? null : snapshotStoreProvider.getIfAvailable();
    }

    private static final int DEFAULT_CHUNK_SIZE = 64 * 1024;
    private static final int MAX_CHUNK_SIZE = 1024 * 1024;
    private static final Charset DEFAULT_CHARSET = StandardCharsets.UTF_8;
    private static final int BASE64_BYTE_GROUP = 3;
    private static final int BINARY_TYPE_SAMPLE_SIZE = 64 * 1024;
    private static final String TEXT_PLAIN = "text/plain";
    private static final String TEXT_DOWNLOAD = "text/plain;charset=UTF-8";
    private static final String APPLICATION_JSON = "application/json";
    private static final String IMAGE_WILDCARD = "image/*";

    @Override
    public CellValueChunk readChunk(DbCellValueChunkReadRequest readCellValueChunkRequest) {
        LargeValueReference reference = readCellValueChunkRequest == null ? null
                : readCellValueChunkRequest.getReference();
        Long offsetParam = readCellValueChunkRequest == null ? null : readCellValueChunkRequest.getOffset();
        Integer limitParam = readCellValueChunkRequest == null ? null : readCellValueChunkRequest.getLimit();
        CellValueFormatEnum format = CellValueFormatEnum.fromRequest(
                readCellValueChunkRequest == null ? null : readCellValueChunkRequest.getFormat());
        long offset = Math.max(0L, offsetParam == null ? 0L : offsetParam);
        int limit = normalizeLimit(limitParam, format);
        IResultSnapshotStore snapshotStore = reference != null && reference.snapshotBacked() ? snapshotStore() : null;
        if (snapshotStore == null) {
            throw new BusinessException("largeCellValue.snapshotExpired");
        }
        return readSnapshotChunk(snapshotStore, reference, offset, limit, format);
    }

    @Override
    public CellValueDownload prepareDownload(LargeValueReference reference, String format) {
        IResultSnapshotStore snapshotStore = reference != null && reference.snapshotBacked() ? snapshotStore() : null;
        if (snapshotStore == null) {
            throw new BusinessException("largeCellValue.snapshotExpired");
        }
        return prepareSnapshotDownload(snapshotStore, reference, format);
    }

    private CellValueChunk readSnapshotChunk(IResultSnapshotStore snapshotStore, LargeValueReference reference,
                                             long offset, int limit, CellValueFormatEnum format) {
        int rowIndex = reference.getRowIndex() == null ? 0 : reference.getRowIndex();
        int columnIndex = reference.getColumnIndex() == null ? 0 : reference.getColumnIndex();
        LargeValueTypeEnum valueType = LargeValueTypeEnum.resolveForRead(reference.getColumnType(),
                reference.getSqlType(), reference.getValueType());
        CellValueFormatEnum effectiveFormat = format.forRead();
        boolean encodedFormat = format.isEncoded();
        boolean binaryLike = valueType.isBinaryLike();
        String value;
        long nextOffset;
        String encoding;
        boolean eof;
        long sizeBytes;
        Long sizeChars;
        if (!binaryLike && !encodedFormat) {
            CharacterChunkResult characterChunk = readCharacterChunk(snapshotStore, reference, rowIndex, columnIndex,
                    offset, limit);
            value = characterChunk.value();
            nextOffset = characterChunk.nextOffset();
            eof = characterChunk.eof();
            sizeBytes = characterChunk.sizeBytes();
            sizeChars = characterChunk.sizeChars();
            encoding = DEFAULT_CHARSET.name();
        } else {
            SnapshotReadChunk chunk = snapshotStore.read(reference.getSnapshotId(), rowIndex, columnIndex, offset,
                    limit);
            byte[] bytes = Base64.getDecoder().decode(chunk.getValue());
            if (encodedFormat) {
                value = format.isBase64() ? chunk.getValue() : BaseEncoding.base16().encode(bytes);
                nextOffset = chunk.getNextOffset();
                encoding = format.code();
            } else {
                boolean base64 = effectiveFormat == CellValueFormatEnum.BASE64;
                value = base64 ? chunk.getValue() : BaseEncoding.base16().encode(bytes);
                nextOffset = chunk.getNextOffset();
                encoding = base64 ? CellValueFormatEnum.BASE64.code() : CellValueFormatEnum.HEX.code();
            }
            eof = chunk.isEof();
            sizeBytes = chunk.getSizeBytes();
            sizeChars = chunk.getSizeChars();
        }
        BinaryContentTypeEnum binaryContentType = binaryLike
                ? detectSnapshotBinaryContentType(snapshotStore, reference, rowIndex, columnIndex, valueType)
                : BinaryContentTypeEnum.UNKNOWN;
        LargeValueTypeEnum displayMode = valueType.withDetectedBinaryContent(binaryContentType);
        return CellValueChunk.builder()
                .value(value)
                .offset(offset)
                .nextOffset(nextOffset)
                .eof(eof)
                .sizeBytes(sizeBytes)
                .sizeChars(sizeChars)
                .encoding(encoding)
                .contentType(previewContentType(displayMode, binaryContentType))
                .displayMode(displayMode.code())
                .build();
    }

    private BinaryContentTypeEnum detectSnapshotBinaryContentType(IResultSnapshotStore snapshotStore,
                                                                 LargeValueReference reference, int rowIndex,
                                                                 int columnIndex, LargeValueTypeEnum valueType) {
        SnapshotReadChunk sample = snapshotStore.read(reference.getSnapshotId(), rowIndex, columnIndex, 0L,
                BINARY_TYPE_SAMPLE_SIZE);
        byte[] bytes = Base64.getDecoder().decode(sample.getValue());
        BinaryContentTypeEnum detected = BinaryContentTypeEnum.detect(bytes);
        return valueType == LargeValueTypeEnum.IMAGE && detected == BinaryContentTypeEnum.UNKNOWN
                ? BinaryContentTypeEnum.PNG
                : detected;
    }

    private record CharacterChunkResult(String value, long nextOffset, boolean eof, long sizeBytes, Long sizeChars) {
    }

    private static final class CharacterReadState {
        private long charOffset;
        private long byteOffset;
        private byte[] pendingBytes = new byte[0];
        private boolean sourceEof;
        private long lastSizeBytes;
        private Long lastSizeChars;

        private void reset() {
            charOffset = 0L;
            byteOffset = 0L;
            pendingBytes = new byte[0];
            sourceEof = false;
            lastSizeBytes = 0L;
            lastSizeChars = null;
        }
    }

    private CharacterChunkResult readCharacterChunk(IResultSnapshotStore snapshotStore, LargeValueReference reference,
                                                      int rowIndex, int columnIndex, long characterOffset,
                                                      int characterLimit) {
        String key = reference.getSnapshotId() + ':' + rowIndex + ':' + columnIndex;
        if (characterReadStates.size() > 4096) {
            characterReadStates.clear();
        }
        CharacterReadState state = characterReadStates.computeIfAbsent(key, ignored -> new CharacterReadState());
        synchronized (state) {
            if (characterOffset < state.charOffset) {
                state.reset();
            }
            boolean touchedStore = false;
            while (true) {
                int usable = completeCharacterPrefix(state.pendingBytes);
                String decoded = new String(state.pendingBytes, 0, usable, DEFAULT_CHARSET);
                if (state.charOffset < characterOffset) {
                    if (state.charOffset + decoded.length() <= characterOffset) {
                        state.charOffset += decoded.length();
                        state.pendingBytes = Arrays.copyOfRange(state.pendingBytes, usable, state.pendingBytes.length);
                        if (state.sourceEof) {
                            if (!touchedStore) {
                                fetchIntoState(snapshotStore, reference.getSnapshotId(), rowIndex, columnIndex, state, 4);
                                touchedStore = true;
                            }
                            return new CharacterChunkResult("", characterOffset, true,
                                    state.lastSizeBytes, state.lastSizeChars);
                        }
                        int skipBytes = (int) Math.min(MAX_CHUNK_SIZE, Math.max(4L, characterOffset - state.charOffset));
                        fetchIntoState(snapshotStore, reference.getSnapshotId(), rowIndex, columnIndex, state, skipBytes);
                        touchedStore = true;
                        continue;
                    }
                    int skipChars = (int) (characterOffset - state.charOffset);
                    int skipBytes = utf8Length(decoded, skipChars);
                    state.pendingBytes = Arrays.copyOfRange(state.pendingBytes, skipBytes, state.pendingBytes.length);
                    state.charOffset = characterOffset;
                    continue;
                }
                if (decoded.length() >= characterLimit || state.sourceEof) {
                    if (!touchedStore) {
                        fetchIntoState(snapshotStore, reference.getSnapshotId(), rowIndex, columnIndex, state, 4);
                        touchedStore = true;
                        usable = completeCharacterPrefix(state.pendingBytes);
                        decoded = new String(state.pendingBytes, 0, usable, DEFAULT_CHARSET);
                    }
                    int endChar = Math.min(decoded.length(), characterLimit);
                    if (endChar > 1 && endChar < decoded.length()
                            && Character.isHighSurrogate(decoded.charAt(endChar - 1))
                            && Character.isLowSurrogate(decoded.charAt(endChar))) {
                        endChar--;
                    }
                    String chunkText = decoded.substring(0, endChar);
                    int consumedBytes = utf8Length(decoded, endChar);
                    state.pendingBytes = Arrays.copyOfRange(state.pendingBytes, consumedBytes, state.pendingBytes.length);
                    state.charOffset += endChar;
                    boolean eof = state.sourceEof && state.pendingBytes.length == 0;
                    return new CharacterChunkResult(chunkText, characterOffset + chunkText.length(), eof,
                            state.lastSizeBytes, state.lastSizeChars);
                }
                int remainingChars = Math.max(1, characterLimit - decoded.length());
                int requestBytes = (int) Math.min(MAX_CHUNK_SIZE, Math.max(4L, remainingChars));
                fetchIntoState(snapshotStore, reference.getSnapshotId(), rowIndex, columnIndex, state, requestBytes);
                touchedStore = true;
            }
        }
    }

    private void fetchIntoState(IResultSnapshotStore snapshotStore, String snapshotId, int rowIndex, int columnIndex,
                                CharacterReadState state, int requestBytes) {
        SnapshotReadChunk chunk = snapshotStore.read(snapshotId, rowIndex, columnIndex, state.byteOffset, requestBytes);
        byte[] chunkBytes = Base64.getDecoder().decode(chunk.getValue());
        if (chunkBytes.length > 0) {
            byte[] combined = new byte[state.pendingBytes.length + chunkBytes.length];
            System.arraycopy(state.pendingBytes, 0, combined, 0, state.pendingBytes.length);
            System.arraycopy(chunkBytes, 0, combined, state.pendingBytes.length, chunkBytes.length);
            state.pendingBytes = combined;
        }
        state.byteOffset = chunk.getNextOffset();
        state.sourceEof = chunk.isEof() || chunkBytes.length == 0;
        state.lastSizeBytes = chunk.getSizeBytes();
        state.lastSizeChars = chunk.getSizeChars();
    }

    private static int completeCharacterPrefix(byte[] bytes) {
        for (int trailing = 1; trailing <= 3 && trailing <= bytes.length; trailing++) {
            byte value = bytes[bytes.length - trailing];
            if ((value & 0xC0) == 0x80) {
                continue;
            }
            return trailing >= utf8SequenceLength(value) ? bytes.length : bytes.length - trailing;
        }
        return bytes.length;
    }

    private static int utf8SequenceLength(byte leadingByte) {
        if ((leadingByte & 0x80) == 0) {
            return 1;
        }
        if ((leadingByte & 0xE0) == 0xC0) {
            return 2;
        }
        if ((leadingByte & 0xF0) == 0xE0) {
            return 3;
        }
        if ((leadingByte & 0xF8) == 0xF0) {
            return 4;
        }
        return 1;
    }

    private static int utf8Length(String text, int endExclusive) {
        return endExclusive <= 0 ? 0 : text.substring(0, endExclusive).getBytes(DEFAULT_CHARSET).length;
    }

    private CellValueDownload prepareSnapshotDownload(IResultSnapshotStore snapshotStore, LargeValueReference reference,
                                                      String format) {
        int rowIndex = reference.getRowIndex() == null ? 0 : reference.getRowIndex();
        int columnIndex = reference.getColumnIndex() == null ? 0 : reference.getColumnIndex();
        LargeValueTypeEnum valueType = LargeValueTypeEnum.resolveForRead(reference.getColumnType(),
                reference.getSqlType(), reference.getValueType());
        CellValueFormatEnum outputFormat = CellValueFormatEnum.fromRequest(format).forDownload();
        SnapshotReadChunk first = snapshotStore.read(reference.getSnapshotId(), rowIndex, columnIndex, 0L,
                BINARY_TYPE_SAMPLE_SIZE);
        byte[] sample = Base64.getDecoder().decode(first.getValue());
        BinaryContentTypeEnum binaryContentType = valueType.isBinaryLike()
                ? BinaryContentTypeEnum.detect(sample)
                : BinaryContentTypeEnum.UNKNOWN;
        LargeValueTypeEnum displayMode = valueType.withDetectedBinaryContent(binaryContentType);
        String fileName = fileName(reference, outputFormat, displayMode, binaryContentType);
        return CellValueDownload.builder()
                .inputStream(new SnapshotContentInputStream(snapshotStore, reference.getSnapshotId(), rowIndex,
                        columnIndex, outputFormat))
                .fileName(fileName)
                .contentType(downloadContentType(outputFormat, displayMode, binaryContentType))
                .build();
    }

    private static final class SnapshotContentInputStream extends InputStream {

        private final IResultSnapshotStore snapshotStore;
        private final String snapshotId;
        private final int rowIndex;
        private final int columnIndex;
        private final CellValueFormatEnum outputFormat;
        private byte[] buffer = new byte[0];
        private int position;
        private long offset;
        private boolean finished;

        private boolean leaseReleased;

        private SnapshotContentInputStream(IResultSnapshotStore snapshotStore, String snapshotId, int rowIndex,
                                           int columnIndex, CellValueFormatEnum outputFormat) {
            this.snapshotStore = snapshotStore;
            this.snapshotId = snapshotId;
            this.rowIndex = rowIndex;
            this.columnIndex = columnIndex;
            this.outputFormat = outputFormat;
            snapshotStore.hold(snapshotId);
        }

        @Override
        public void close() {
            releaseLease();
        }

        private void releaseLease() {
            if (!leaseReleased) {
                leaseReleased = true;
                snapshotStore.unhold(snapshotId);
            }
        }

        @Override
        public int read() throws IOException {
            byte[] single = new byte[1];
            int read = read(single, 0, 1);
            return read < 0 ? -1 : single[0] & 0xFF;
        }

        @Override
        public int read(byte[] target, int targetOffset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            if (position >= buffer.length) {
                if (finished || !fill()) {
                    releaseLease();
                    return -1;
                }
            }
            int available = Math.min(length, buffer.length - position);
            System.arraycopy(buffer, position, target, targetOffset, available);
            position += available;
            return available;
        }

        private boolean fill() {
            // An encoded window must be a multiple of three bytes, otherwise each window is encoded separately and the
            // concatenation is not valid base64.
            int window = outputFormat.isEncoded() ? MAX_CHUNK_SIZE - (MAX_CHUNK_SIZE % BASE64_BYTE_GROUP) : MAX_CHUNK_SIZE;
            SnapshotReadChunk chunk = snapshotStore.read(snapshotId, rowIndex, columnIndex, offset, window);
            byte[] bytes = Base64.getDecoder().decode(chunk.getValue());
            offset = chunk.getNextOffset();
            finished = chunk.isEof();
            if (bytes.length == 0) {
                return false;
            }
            if (outputFormat.isEncoded()) {
                buffer = outputFormat.isBase64() ? Base64.getEncoder().encode(bytes)
                        : BaseEncoding.base16().encode(bytes).getBytes(DEFAULT_CHARSET);
            } else {
                buffer = bytes;
            }
            position = 0;
            return true;
        }
    }

    private int normalizeLimit(Integer limit, CellValueFormatEnum format) {
        int resolved = limit == null || limit <= 0 ? DEFAULT_CHUNK_SIZE : limit;
        resolved = Math.min(resolved, MAX_CHUNK_SIZE);
        if (format.isBase64() && resolved < BASE64_BYTE_GROUP) {
            return BASE64_BYTE_GROUP;
        }
        if (format.isBase64() && resolved > BASE64_BYTE_GROUP) {
            return resolved - (resolved % BASE64_BYTE_GROUP);
        }
        return resolved;
    }


    private String fileName(LargeValueReference reference, CellValueFormatEnum format, LargeValueTypeEnum valueType,
                            BinaryContentTypeEnum binaryContentType) {
        String base = StringUtils.defaultIfBlank(reference.getTableName(), "cell")
                + "-" + StringUtils.defaultIfBlank(reference.getColumnName(), "value");
        return sanitize(base) + suffix(format, valueType, binaryContentType);
    }


    private String downloadContentType(CellValueFormatEnum format, LargeValueTypeEnum valueType,
                                       BinaryContentTypeEnum binaryContentType) {
        if (format.isEncoded() || !valueType.isBinaryLike()) {
            return TEXT_DOWNLOAD;
        }
        return binaryContentType == null ? BinaryContentTypeEnum.UNKNOWN.contentType() : binaryContentType.contentType();
    }


    private String previewContentType(LargeValueTypeEnum displayMode, BinaryContentTypeEnum binaryContentType) {
        return switch (displayMode) {
            case IMAGE -> binaryContentType == null || binaryContentType == BinaryContentTypeEnum.UNKNOWN
                    ? IMAGE_WILDCARD
                    : binaryContentType.contentType();
            case BINARY -> binaryContentType == null
                    ? BinaryContentTypeEnum.UNKNOWN.contentType()
                    : binaryContentType.contentType();
            case JSON -> APPLICATION_JSON;
            default -> TEXT_PLAIN;
        };
    }

    private String suffix(CellValueFormatEnum format, LargeValueTypeEnum valueType,
                          BinaryContentTypeEnum binaryContentType) {
        return switch (format) {
            case HEX -> ".hex.txt";
            case BASE64 -> ".base64.txt";
            case TEXT -> valueType == LargeValueTypeEnum.JSON ? ".json" : ".txt";
            default -> rawSuffix(valueType, binaryContentType);
        };
    }

    private String rawSuffix(LargeValueTypeEnum valueType, BinaryContentTypeEnum binaryContentType) {
        if (valueType == LargeValueTypeEnum.JSON) {
            return ".json";
        }
        if (valueType == LargeValueTypeEnum.TEXT) {
            return ".txt";
        }
        return valueType.isBinaryLike() && binaryContentType != null ? binaryContentType.extension() : ".bin";
    }

    private String sanitize(String value) {
        return value.replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
    }


}
