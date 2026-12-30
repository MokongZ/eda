package com.eda.web;

import com.eda.web.security.ApiAccess;
import com.eda.config.ApiSecurityProperties.Role;
import com.eda.config.SnapshotProperties;
import com.eda.connector.drop.LocalDropConnector;
import com.eda.config.DropProperties;
import com.eda.exception.EdaException;
import com.eda.service.DropAutoExtractService;
import com.eda.store.LocalSnapshotStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Receives exactly one snapshot bundle per upload, publishes it under an opaque immutable reference. */
@RestController
@RequestMapping("/api/drop")
public class SnapshotDropController {
    private static final Logger log = LoggerFactory.getLogger(SnapshotDropController.class);
    private static final int MAX_PARTS = 10_000;
    private static final long MAX_FILE_BYTES = 64L * 1024 * 1024;
    private static final long MAX_BUNDLE_BYTES = 1024L * 1024 * 1024;
    private final SnapshotProperties props;
    private final DropAutoExtractService autoExtract;
    @org.springframework.beans.factory.annotation.Autowired
    private DropProperties dropProperties;
    @org.springframework.beans.factory.annotation.Autowired
    private com.eda.service.ExtractionService extraction;

    public SnapshotDropController(SnapshotProperties props, DropAutoExtractService autoExtract) {
        this.props = props;
        this.autoExtract = autoExtract;
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, Object> upload(@RequestParam("file") MultipartFile file) {
        ApiAccess.requireAnySourceTarget(Role.INGESTOR,dropSource(),ApiAccess.FIXTURE_TARGET);
        Path dropDir = Path.of(props.dropDir()).toAbsolutePath().normalize();
        Path stage = null;
        String bundleRef = "snapshot_upload_" + UUID.randomUUID().toString().replace("-", "");
        List<String> entries = new ArrayList<>();
        Set<String> names = new HashSet<>();
        String top = null;
        long bytes = 0;
        try {
            Files.createDirectories(dropDir);
            stage = Files.createTempDirectory(dropDir, ".upload-");
            try (InputStream in = new BufferedInputStream(file.getInputStream());
                 ZipInputStream zip = new ZipInputStream(in)) {
                ZipEntry entry;
                while ((entry = zip.getNextEntry()) != null) {
                    String name = entry.getName();
                    if (name.length() > 512 || name.startsWith("/") || name.contains("\\") || name.contains("..")) {
                        throw new EdaException("illegal zip entry (path traversal)");
                    }
                    if (!names.add(name) || names.size() > MAX_PARTS + 2) {
                        throw new EdaException("duplicate or excessive zip entries");
                    }
                    String[] segments = name.split("/", -1);
                    if (segments.length != 2 || !segments[0].matches("snapshot_[A-Za-z0-9._-]{1,200}")) {
                        throw new EdaException("expected a single snapshot_* top-level folder");
                    }
                    if (top == null) {
                        top = segments[0];
                    } else if (!top.equals(segments[0])) {
                        throw new EdaException("upload must contain exactly one snapshot bundle");
                    }
                    String child = segments[1];
                    if (entry.isDirectory()) {
                        if (!child.isEmpty()) {
                            throw new EdaException("nested directories are not allowed");
                        }
                        int unexpected = zip.read();
                        if (unexpected != -1) {
                            // Do not drain a malicious directory body via closeEntry().
                            throw new EdaException("zip directory must be empty");
                        }
                        zip.closeEntry();
                        continue;
                    }
                    if (!child.equals("metadata.json") && !child.matches("part_(0|[1-9][0-9]{0,4})\\.json")) {
                        throw new EdaException("unexpected zip file");
                    }
                    long fileBytes = 0;
                    try (var out = Files.newOutputStream(stage.resolve(child), StandardOpenOption.CREATE_NEW)) {
                        byte[] buffer = new byte[8192];
                        int n;
                        while ((n = zip.read(buffer)) != -1) {
                            fileBytes += n;
                            bytes += n;
                            if (fileBytes > MAX_FILE_BYTES || bytes > MAX_BUNDLE_BYTES) {
                                throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,
                                        "snapshot upload exceeds configured limits");
                            }
                            out.write(buffer, 0, n);
                        }
                    }
                    entries.add(child);
                    zip.closeEntry();
                }
            }
            var metadata=LocalSnapshotStore.validateRawBundle(stage);
            ApiAccess.require(Role.INGESTOR,dropSource(),metadata.scopeKey());
            // Generated unique basename and isolated staging directory eliminate shared-name overwrite.
            Files.move(stage, dropDir.resolve(bundleRef), StandardCopyOption.ATOMIC_MOVE);
            stage = null;
        } catch (IOException e) {
            throw new EdaException("snapshot upload failed", e);
        } finally {
            if (stage != null) {
                try (var walk = Files.walk(stage)) {
                    for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                        Files.deleteIfExists(p);
                    }
                } catch (IOException e) {
                    log.warn("failed to clean uncommitted upload staging");
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("bundleRef", bundleRef);
        out.put("files", entries.size());
        out.put("entries", entries.stream().map(e -> bundleRef + "/" + e).toList());
        out.put("autoExtract", autoExtract.triggerForBatch(dropDir, bundleRef));
        return out;
    }

    private String dropSource(){return dropProperties==null?LocalDropConnector.DEFAULT_DATA_SOURCE_ID:dropProperties.dataSourceId();}

    @GetMapping
    public Map<String, Object> list() {
        ApiAccess.role(Role.OBSERVER);
        Path dropDir = Path.of(props.dropDir()).toAbsolutePath().normalize();
        List<String> snapshots = new ArrayList<>();
        if (Files.isDirectory(dropDir, LinkOption.NOFOLLOW_LINKS)) {
            try (var stream = Files.list(dropDir)) {
                stream.filter(p -> Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS))
                        .filter(p -> p.getFileName().toString().startsWith("snapshot_"))
                        .filter(p -> {
                            String scope=LocalDropConnector.readScopeKeyOf(p,LocalSnapshotStore.defaultMapper());
                            return scope!=null&&ApiAccess.visible(dropSource(),scope)
                                    && extraction.ownsBundle(p.getFileName().toString(),dropSource(),scope,ApiAccess.FIXTURE_TARGET);
                        })
                        .sorted()
                        .forEach(p -> snapshots.add(p.getFileName().toString()));
            } catch (IOException e) {
                throw new EdaException("cannot list published bundles", e);
            }
        }
        return Map.of("snapshots", snapshots);
    }
}
