package com.dataops.platform.filestorage.service;

import com.dataops.platform.common.model.DataRecord;
import com.dataops.platform.persistence.entity.PersistedRecord;
import com.dataops.platform.persistence.service.PersistenceService;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVPrinter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * Streams a database table out in JSON, CSV or a custom binary framing.
 *
 * <p>Every export is paged: the {@link StreamingResponseBody} reads one page of
 * {@code app.export.chunk-size} records at a time (ordered by {@code id ASC}),
 * writes it to the response and then discards it. Heap usage is bounded by the
 * chunk size instead of the size of the table, which removes the OOM risk of
 * the old {@code persistenceService.findAll()} implementation.
 *
 * <p>Each page read is executed in its own {@code @Transactional(readOnly =
 * true)} call inside {@link PersistenceService}. A single transaction cannot be
 * held open across the async streaming callback, and a per-chunk snapshot is
 * sufficient for an export.
 */
@Service
public class FileExportService {

    private static final DateTimeFormatter FILE_TS = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");
    private static final Sort ID_ASC = Sort.by(Sort.Direction.ASC, "id");

    private final PersistenceService persistenceService;
    private final ObjectMapper objectMapper;

    /**
     * Number of rows fetched per page while streaming. The field initializer is
     * the fallback for manual construction (tests); Spring overrides it with
     * the configured property.
     */
    @Value("${app.export.chunk-size:500}")
    private int chunkSize = 500;

    public FileExportService(PersistenceService persistenceService, ObjectMapper objectMapper) {
        this.persistenceService = persistenceService;
        this.objectMapper = objectMapper;
        this.objectMapper.findAndRegisterModules();
    }

    private Page<PersistedRecord> readPage(int pageNumber) {
        return persistenceService.findAllPaged(
                PageRequest.of(pageNumber, chunkSize, ID_ASC));
    }

    /**
     * Export all records as a JSON array, written one page at a time.
     *
     * @return ResponseEntity with JSON file attachment
     */
    public ResponseEntity<StreamingResponseBody> exportAsJson() {
        StreamingResponseBody body = outputStream -> {
            try (JsonGenerator generator = objectMapper.getFactory().createGenerator(outputStream)) {
                generator.setCodec(objectMapper);
                generator.useDefaultPrettyPrinter();
                generator.writeStartArray();

                int pageNumber = 0;
                while (true) {
                    Page<PersistedRecord> page = readPage(pageNumber);
                    for (PersistedRecord persisted : page.getContent()) {
                        generator.writeObject(toDataRecord(persisted));
                    }
                    // Flush each chunk so the client receives bytes before the
                    // whole table has been serialized.
                    generator.flush();
                    if (!page.hasNext()) {
                        break;
                    }
                    pageNumber++;
                }

                generator.writeEndArray();
                generator.flush();
            }
        };

        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=dataops_" + timestamp() + ".json")
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    /**
     * Export all records as CSV, writing the header once and rows page by page.
     * Column order, timestamp formatting and escaping are unchanged from the
     * buffered implementation.
     *
     * @return ResponseEntity with CSV file attachment
     */
    public ResponseEntity<StreamingResponseBody> exportAsCsv() {
        StreamingResponseBody body = outputStream -> {
            try (OutputStreamWriter writer = new OutputStreamWriter(outputStream, StandardCharsets.UTF_8);
                 CSVPrinter csvPrinter = new CSVPrinter(writer, CSVFormat.DEFAULT.builder()
                         .setHeader("ID", "Source", "Type", "Timestamp", "Payload")
                         .build())) {

                int pageNumber = 0;
                while (true) {
                    Page<PersistedRecord> page = readPage(pageNumber);
                    for (PersistedRecord persisted : page.getContent()) {
                        DataRecord r = toDataRecord(persisted);
                        String payloadJson = objectMapper.writeValueAsString(r.getPayload());
                        csvPrinter.printRecord(
                                r.id(),
                                r.getSource(),
                                r.getType(),
                                r.getTimestamp().atOffset(ZoneOffset.UTC),
                                payloadJson
                        );
                    }
                    csvPrinter.flush();
                    if (!page.hasNext()) {
                        break;
                    }
                    pageNumber++;
                }
            }
        };

        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=dataops_" + timestamp() + ".csv")
                .contentType(MediaType.parseMediaType("text/csv; charset=utf-8"))
                .body(body);
    }

    /**
     * Export all records in the custom binary format produced by
     * {@link BinaryRecordSerializer}.
     *
     * <p>The stream starts with the total record count (sourced from the first
     * page's {@code totalElements}) followed by length-prefixed record frames.
     * Frames are written page by page and flushed per chunk, so only one page
     * is ever resident in memory. The wire format is unchanged.
     */
    public ResponseEntity<StreamingResponseBody> exportAsBinary() {
        StreamingResponseBody body = outputStream -> {
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(outputStream, 8192));
            Page<PersistedRecord> page = readPage(0);
            out.writeInt((int) page.getTotalElements());

            int pageNumber = 0;
            while (true) {
                for (PersistedRecord persisted : page.getContent()) {
                    byte[] frame = encodeFrame(persisted);
                    out.writeInt(frame.length);
                    out.write(frame);
                }
                out.flush();
                if (!page.hasNext()) {
                    break;
                }
                page = readPage(++pageNumber);
            }
        };

        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=dataops_" + timestamp() + ".bin")
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(body);
    }

    private byte[] encodeFrame(PersistedRecord persisted) throws IOException {
        ByteArrayOutputStream frame = new ByteArrayOutputStream(256);
        try (DataOutputStream frameOut = new DataOutputStream(frame)) {
            BinaryRecordSerializer.writeRecord(
                    frameOut,
                    persisted.getId(),
                    persisted.getSource(),
                    persisted.getType(),
                    persisted.getIngestedAt(),
                    persisted.getPayload());
        }
        return frame.toByteArray();
    }

    private String timestamp() {
        return Instant.now().atZone(ZoneOffset.UTC).format(FILE_TS);
    }

    private DataRecord toDataRecord(PersistedRecord persisted) {
        return DataRecord.builder()
                .key(String.valueOf(persisted.getId()))
                .source(persisted.getSource())
                .type(persisted.getType())
                .payload(persisted.getPayload())
                .timestamp(persisted.getIngestedAt().atZone(ZoneOffset.systemDefault()).toInstant())
                .build();
    }
}
