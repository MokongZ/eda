package com.eda.store;

import com.eda.diff.SnapshotDiffDetector;
import com.eda.domain.model.ExternalResource;
import com.eda.domain.model.SnapshotMeta;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Local filesystem content-addressed {@link SnapshotStore}.
 *
 * <p>Snapshot bundle contract:
 * <ul>
 *   <li>{@code metadata.json}: {@code {batchId, scopeKey, recordCount, partCount}}</li>
 *   <li>{@code part_0.json .. part_{N-1}.json}: JSON array of {@link ExternalResource}</li>
 * </ul>
 */
public class LocalSnapshotStore implements SnapshotStore {

    public static final String METADATA = "metadata.json";
    public static final String PART_PREFIX = "part_";
    private static final String FINGERPRINT = ".content-fingerprint";
    private static final TypeReference<List<ExternalResource>> LIST_RES = new TypeReference<>() {};

    private final Path root;
    private final ObjectMapper mapper;

    public LocalSnapshotStore(Path root) {
        this(root, defaultMapper());
    }

    public LocalSnapshotStore(Path root, ObjectMapper mapper) {
        this.root = root;
        this.mapper = mapper;
    }

    public static ObjectMapper defaultMapper() {
        ObjectMapper m = new ObjectMapper();
        m.registerModule(new JavaTimeModule());
        m.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        return m;
    }

    @Override
    public SnapshotMeta ingest(Path rawDir, long runId, String dataSourceId, String scopeKey) {
        Metadata md = readMetadata(rawDir);
        if (!scopeKey.equals(md.scopeKey())) {
            throw new SnapshotInvalidException("snapshot scope mismatch");
        }
        if (md.recordCount() == 0) {
            throw new SnapshotInvalidException("empty snapshot requires review");
        }
        try (Stream<Path> files = Files.list(rawDir)) {
            long parts = files.filter(p -> p.getFileName().toString().matches("part_[0-9]+[.]json")).count();
            if (parts != md.partCount()) {
                throw new SnapshotInvalidException("partCount mismatch");
            }
        } catch (IOException e) {
            throw new SnapshotInvalidException("cannot enumerate parts", e);
        }
        long totalResources = 0;
        long totalRelations = 0;
        for (int i = 0; i < md.partCount(); i++) {
            List<ExternalResource> part = readPart(rawDir, i);
            totalResources += part.size();
            for (ExternalResource r : part) {
                if (r.relations() != null) {
                    totalRelations += r.relations().size();
                }
            }
        }
        if (totalResources != md.recordCount()) {
            throw new SnapshotInvalidException(
                    "recordCount mismatch: metadata=" + md.recordCount() + " actual=" + totalResources);
        }

        String fingerprint = fingerprint(rawDir, md);
        String snapshotId = resolveSnapshotId(md.batchId(), fingerprint);
        Path target = location(snapshotId);
        copyDir(rawDir, target);
        writeFingerprint(target, fingerprint);
        return SnapshotMeta.ready(
                snapshotId,
                runId,
                dataSourceId,
                scopeKey,
                target.toString(),
                fingerprint,
                totalResources,
                totalRelations);
    }

    @Override
    public Iterator<ExternalResource> resources(String snapshotId) {
        Path dir = location(snapshotId);
        if (!Files.isDirectory(dir)) {
            throw new SnapshotInvalidException("snapshot dir missing: " + dir);
        }
        Metadata md = readMetadata(dir);
        List<ExternalResource> all = new ArrayList<>();
        for (int i = 0; i < md.partCount(); i++) {
            all.addAll(readPart(dir, i));
        }
        all.sort(SnapshotDiffDetector.IDENTITY_ORDER);
        return all.iterator();
    }

    @Override
    public boolean exists(String snapshotId) {
        return snapshotId != null
                && Files.isDirectory(location(snapshotId))
                && Files.isRegularFile(location(snapshotId).resolve(METADATA));
    }

    @Override
    public Path location(String snapshotId) {
        return root.resolve(snapshotId);
    }

    @Override
    public void delete(String snapshotId) {
        Path dir = location(snapshotId);
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder())
                    .forEach(
                            p -> {
                                try {
                                    Files.deleteIfExists(p);
                                } catch (IOException e) {
                                    throw new UncheckedIOException("failed deleting " + p, e);
                                }
                            });
        } catch (IOException e) {
            throw new UncheckedIOException("failed deleting snapshot dir " + dir, e);
        }
    }

    @Override
    public void validateDeletions(String previousId, String currentId, long deleted, double maxRatio) {
        Metadata before = readMetadata(location(previousId));
        Metadata after = readMetadata(location(currentId));
        if (!after.complete() || !before.scopeKey().equals(after.scopeKey())
                || after.recordCount() == 0 || before.recordCount() == 0
                || !(maxRatio >= 0 && maxRatio <= 1) || deleted > before.recordCount() * maxRatio) {
            throw new SnapshotInvalidException("inferred deletions require review: " + deleted);
        }
    }

    private Metadata readMetadata(Path dir) {
        Path mdPath = dir.resolve(METADATA);
        if (!Files.isRegularFile(mdPath)) {
            throw new SnapshotInvalidException("missing metadata.json in " + dir);
        }
        try {
            var tree = mapper.readTree(mdPath.toFile());
            if (tree == null || !tree.isObject() || !tree.path("scopeKey").isTextual()
                    || tree.path("scopeKey").asText().isBlank()
                    || !tree.path("recordCount").isIntegralNumber() || !tree.path("partCount").isIntegralNumber()) {
                throw new SnapshotInvalidException("invalid snapshot metadata");
            }
            // Legacy bundles remain readable, but cannot authorize inferred deletions.
            if ((tree.has("kind") || tree.has("complete"))
                    && (!"FULL".equals(tree.path("kind").asText()) || !tree.path("complete").isBoolean()
                    || !tree.path("complete").booleanValue())) {
                throw new SnapshotInvalidException("only complete FULL snapshots are accepted");
            }
            Metadata md = mapper.treeToValue(tree, Metadata.class);
            if (md.batchId() == null || md.batchId().isBlank()) {
                throw new SnapshotInvalidException("metadata.batchId must not be blank");
            }
            if (md.partCount() < 0 || md.recordCount() < 0) {
                throw new SnapshotInvalidException("metadata counts must be >= 0");
            }
            return md;
        } catch (IOException e) {
            throw new SnapshotInvalidException("invalid metadata.json in " + dir + ": " + e.getMessage(), e);
        }
    }

    private List<ExternalResource> readPart(Path dir, int index) {
        Path partPath = dir.resolve(PART_PREFIX + index + ".json");
        if (!Files.isRegularFile(partPath)) {
            throw new SnapshotInvalidException("missing part file: " + partPath.getFileName());
        }
        try {
            List<ExternalResource> list = mapper.readValue(partPath.toFile(), LIST_RES);
            return list == null ? List.of() : list;
        } catch (IOException e) {
            throw new SnapshotInvalidException("invalid part file " + partPath.getFileName(), e);
        }
    }

    private String resolveSnapshotId(String batchId, String fingerprint) {
        Path plain = location(batchId);
        if (!Files.isDirectory(plain)) {
            return batchId;
        }
        String stored = readFingerprint(plain);
        if (fingerprint.equals(stored)) {
            return batchId;
        }
        String derived = batchId + "-" + fingerprint.substring(0, 8);
        String storedDerived = readFingerprint(location(derived));
        if (storedDerived != null && !storedDerived.equals(fingerprint)) {
            return batchId + "-" + fingerprint;
        }
        return derived;
    }

    private String fingerprint(Path dir, Metadata md) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update((md.recordCount() + ":" + md.partCount()).getBytes(StandardCharsets.UTF_8));
            List<Path> files;
            try (Stream<Path> s = Files.walk(dir)) {
                files =
                        s.filter(Files::isRegularFile)
                                .filter(p -> !p.getFileName().toString().startsWith("."))
                                .sorted()
                                .toList();
            }
            for (Path p : files) {
                digest.update(dir.relativize(p).toString().getBytes(StandardCharsets.UTF_8));
                digest.update(Files.readAllBytes(p));
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (IOException e) {
            throw new UncheckedIOException("fingerprint failed: " + dir, e);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private String readFingerprint(Path dir) {
        Path f = dir.resolve(FINGERPRINT);
        if (!Files.isRegularFile(f)) {
            return null;
        }
        try {
            return Files.readString(f, StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            return null;
        }
    }

    private void writeFingerprint(Path dir, String fingerprint) {
        try {
            Files.writeString(dir.resolve(FINGERPRINT), fingerprint, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot write fingerprint: " + dir, e);
        }
    }

    private void copyDir(Path source, Path target) {
        try {
            Files.createDirectories(target);
            try (Stream<Path> s = Files.walk(source)) {
                for (Path p : s.toList()) {
                    Path rel = source.relativize(p);
                    if (rel.toString().isEmpty()) {
                        continue;
                    }
                    Path dest = target.resolve(rel);
                    if (Files.isDirectory(p)) {
                        Files.createDirectories(dest);
                    } else {
                        Files.createDirectories(dest.getParent());
                        Files.copy(p, dest, StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cannot copy snapshot dir " + source + " -> " + target, e);
        }
    }

    public record Metadata(
            String batchId, String scopeKey, long recordCount, int partCount, String kind, boolean complete) {}
}
