package com.eda.web;

import com.eda.domain.model.ExternalResource;
import com.eda.store.SnapshotRawWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ApiIntegrationTest {

    @Autowired private MockMvc mvc;

    @TempDir Path tempDir;

    @Test
    void uploadZipTriggersAutoExtractAndExposesRunAndSnapshots() throws Exception {
        String scope = "API-" + UUID.randomUUID().toString().substring(0, 8);
        String dirName = "snapshot_" + scope;
        Path bundleDir = tempDir.resolve(dirName);
        SnapshotRawWriter.write(
                bundleDir,
                "api-batch-" + scope,
                scope,
                List.of(
                        new ExternalResource(
                                "mod-1", "REQ-100", "Requirement", "Brake", "Must stop", null, false,
                                null, null, Map.of("asil", "D"), List.of())),
                10);

        byte[] zipBytes = zipDir(bundleDir, dirName);
        MockMultipartFile file =
                new MockMultipartFile("file", dirName + ".zip", "application/zip", zipBytes);

        mvc.perform(multipart("/api/drop").file(file))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.autoExtract.results[0].scopeKey").value(scope))
                .andExpect(jsonPath("$.autoExtract.results[0].runId").isNumber());

        mvc.perform(get("/api/extractions/999999"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status").value(404));
    }

    @Test
    void rejectsZipSlipUpload() throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            zos.putNextEntry(new ZipEntry("../evil.txt"));
            zos.write("nope".getBytes());
            zos.closeEntry();
        }
        MockMultipartFile file =
                new MockMultipartFile("file", "evil.zip", "application/zip", baos.toByteArray());

        mvc.perform(multipart("/api/drop").file(file))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));
    }

    private static byte[] zipDir(Path dir, String topDirName) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos);
                var stream = Files.walk(dir)) {
            for (Path p : stream.filter(Files::isRegularFile).toList()) {
                String entryName = topDirName + "/" + dir.relativize(p).toString().replace('\\', '/');
                zos.putNextEntry(new ZipEntry(entryName));
                zos.write(Files.readAllBytes(p));
                zos.closeEntry();
            }
        }
        return baos.toByteArray();
    }
}
