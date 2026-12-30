package com.eda.web;

import com.eda.config.SnapshotProperties;
import com.eda.exception.EdaException;
import com.eda.service.DropAutoExtractService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class SnapshotDropControllerValidationTest {
    @TempDir Path tempDir;

    @org.junit.jupiter.api.BeforeEach
    void authenticatedFixture() {
        var request=new org.springframework.mock.web.MockHttpServletRequest();
        request.setAttribute(com.eda.web.security.ApiAccess.class.getName()+".principal",
            new com.eda.config.ApiSecurityProperties.Token("test","0".repeat(64),
                    java.util.Set.of(com.eda.config.ApiSecurityProperties.Role.INGESTOR),
                    java.util.List.of(new com.eda.config.ApiSecurityProperties.Grant("*","*","*"))));
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(new org.springframework.web.context.request.ServletRequestAttributes(request));
    }
    @org.junit.jupiter.api.AfterEach
    void clearAuthentication(){org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();}

    @Test
    void refusesDirectoryWithDataBeforePublishing() throws Exception {
        var auto = mock(DropAutoExtractService.class);
        Path drop = tempDir.resolve("drop");
        var controller = new SnapshotDropController(new SnapshotProperties(tempDir.resolve("store").toString(), 7, drop.toString()), auto);
        byte[] archive;
        try (var bytes = new ByteArrayOutputStream(); var zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("snapshot_bad/"));
            zip.write(new byte[]{1,2,3});
            zip.closeEntry();
            zip.finish();
            archive = bytes.toByteArray();
        }
        assertThrows(EdaException.class, () -> controller.upload(new MockMultipartFile("file", archive)));
        verifyNoInteractions(auto);
        assertNothingPublished(drop);
    }

    @Test
    void invalidPartsAndScopeDoNotPublishOrTrigger() throws Exception {
        var auto = mock(DropAutoExtractService.class);
        Path drop = tempDir.resolve("drop");
        var controller = new SnapshotDropController(new SnapshotProperties(tempDir.resolve("store").toString(), 7, drop.toString()), auto);
        String record = "{\"containerKey\":\"c\",\"externalId\":\"id\",\"resourceType\":\"R\"}";
        record Case(String scope, long count, String part) {}
        for (Case invalid : List.of(new Case("A",1,"["),
                new Case("A",2,"[" + record + "]"), new Case("A",1,"[null]"),
                new Case("A",2,"[" + record + "," + record + "]"),
                new Case(" A ",1,"[" + record + "]"),
                new Case("\\u0001A",1,"[" + record + "]"),
                new Case("A\\u0000",1,"[" + record + "]"))) {
            byte[] archive;
            try (var bytes = new ByteArrayOutputStream(); var zip = new ZipOutputStream(bytes)) {
                zip.putNextEntry(new ZipEntry("snapshot_bad/metadata.json"));
                zip.write(("{\"scopeKey\":\"" + invalid.scope() + "\",\"batchId\":\"b\",\"partCount\":1,\"recordCount\":"
                        + invalid.count() + "}").getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
                zip.putNextEntry(new ZipEntry("snapshot_bad/part_0.json"));
                zip.write(invalid.part().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
                zip.finish();
                archive = bytes.toByteArray();
            }
            assertThrows(EdaException.class, () -> controller.upload(new MockMultipartFile("file", archive)));
            assertNothingPublished(drop);
        }
        verifyNoInteractions(auto);
    }

    private static void assertNothingPublished(Path drop) throws Exception {
        try (var children = Files.list(drop)) {
            assertFalse(children.anyMatch(p -> p.getFileName().toString().startsWith("snapshot_")
                    || p.getFileName().toString().startsWith(".upload-")));
        }
    }
}
