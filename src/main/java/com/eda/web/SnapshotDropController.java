package com.eda.web;

import com.eda.config.SnapshotProperties;
import com.eda.exception.EdaException;
import com.eda.service.DropAutoExtractService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Snapshot bundle upload endpoint (with zip-slip protection + optional auto-extraction). */
@RestController
@RequestMapping("/api/drop")
public class SnapshotDropController {

    private static final Logger log = LoggerFactory.getLogger(SnapshotDropController.class);

    private final SnapshotProperties props;
    private final DropAutoExtractService autoExtract;

    public SnapshotDropController(SnapshotProperties props, DropAutoExtractService autoExtract) {
        this.props = props;
        this.autoExtract = autoExtract;
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, Object> upload(@RequestParam("file") MultipartFile file) {
        Path dropDir = Path.of(props.dropDir()).toAbsolutePath();
        try {
            Files.createDirectories(dropDir);
        } catch (IOException e) {
            throw new EdaException("cannot create drop dir " + dropDir, e);
        }
        List<String> extracted = new ArrayList<>();
        int count = 0;
        try (InputStream in = new BufferedInputStream(file.getInputStream());
                ZipInputStream zip = new ZipInputStream(in)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                String name = entry.getName().replace('\\', '/');
                if (name.startsWith("/") || name.contains("..")) {
                    throw new EdaException("illegal zip entry (path traversal): " + name);
                }
                Path target = dropDir.resolve(name).normalize();
                if (!target.startsWith(dropDir)) {
                    throw new EdaException("illegal zip entry (outside drop dir): " + name);
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(zip, target, StandardCopyOption.REPLACE_EXISTING);
                    extracted.add(name);
                    count++;
                }
            }
        } catch (IOException e) {
            throw new EdaException("cannot extract uploaded snapshot: " + e.getMessage(), e);
        }
        log.info("[drop] uploaded {} ({} files) -> {}", file.getOriginalFilename(), count, dropDir);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("files", count);
        out.put("entries", extracted);
        out.put("autoExtract", autoExtract.triggerFor(dropDir, extracted));
        return out;
    }

    @GetMapping
    public Map<String, Object> list() {
        Path dropDir = Path.of(props.dropDir()).toAbsolutePath();
        List<String> snapshots = new ArrayList<>();
        if (Files.isDirectory(dropDir)) {
            try (var stream = Files.list(dropDir)) {
                stream.filter(Files::isDirectory)
                        .filter(p -> p.getFileName().toString().startsWith("snapshot_"))
                        .sorted()
                        .forEach(p -> snapshots.add(p.getFileName().toString()));
            } catch (IOException e) {
                throw new EdaException("cannot list drop dir " + dropDir, e);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dropDir", dropDir.toString());
        out.put("snapshots", snapshots);
        return out;
    }
}
