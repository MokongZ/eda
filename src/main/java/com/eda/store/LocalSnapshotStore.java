package com.eda.store;

import com.eda.domain.model.ExternalResource;
import com.eda.domain.model.ExtractionScope;
import com.eda.domain.model.SnapshotMeta;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Immutable local snapshot publication. Only committed directories are readable. */
public class LocalSnapshotStore implements SnapshotStore {
    public static final String METADATA = "metadata.json";
    public static final String PART_PREFIX = "part_";
    private static final String FINGERPRINT = ".content-fingerprint";
    private static final Pattern NEW_ID = Pattern.compile("snap-[a-f0-9]{64}");
    private static final String SOURCE_PROOF = ".source-proof.json";
    private static final System.Logger LOG = System.getLogger(LocalSnapshotStore.class.getName());
    private static final Object PUBLICATION_MONITOR = new Object();
    private static final int MAX_PARTS = 10_000;
    private static final long MAX_FILE_BYTES = 64L * 1024 * 1024;
    private static final long MAX_BUNDLE_BYTES = 1024L * 1024 * 1024;
    private final Path root;
    private final ObjectMapper mapper;

    public LocalSnapshotStore(Path root) {
        this(root, defaultMapper());
    }

    public LocalSnapshotStore(Path root, ObjectMapper mapper) {
        this.root = root.toAbsolutePath().normalize();
        this.mapper = mapper.copy()
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    public static ObjectMapper defaultMapper() {
        ObjectMapper m = new ObjectMapper();
        m.registerModule(new JavaTimeModule());
        m.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        return m;
    }

    @Override
    public SnapshotMeta ingest(Path rawDir, long runId, String dataSourceId, String scopeKey) {
        if (dataSourceId == null || dataSourceId.isBlank() || scopeKey == null || scopeKey.isBlank()) {
            throw new SnapshotInvalidException("source and scope must be nonblank");
        }
        Path source = rawDir.toAbsolutePath().normalize();
        Path stage = null;
        try {
            if (!Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) {
                throw new SnapshotInvalidException("raw snapshot must be a regular directory");
            }
            Files.createDirectories(root);
            stage = Files.createTempDirectory(root, ".stage-");
            // Copy metadata first, validate only our private copy, then copy the exact declared parts.
            long totalBytes = copyBounded(source.resolve(METADATA), stage.resolve(METADATA), MAX_FILE_BYTES);
            Metadata md = readMetadata(stage);
            if (!scopeKey.equals(md.scopeKey())) {
                throw new SnapshotInvalidException("metadata scope does not match requested scope");
            }
            Set<String> expected = new HashSet<>();
            expected.add(METADATA);
            for (int i = 0; i < md.partCount(); i++) {
                expected.add(partName(i));
            }
            try (Stream<Path> listing = Files.list(source)) {
                Iterator<Path> entries = listing.iterator();
                Set<String> seen = new HashSet<>();
                while (entries.hasNext()) {
                    Path p = entries.next();
                    String name = p.getFileName().toString();
                    if (!expected.contains(name) || !Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                        throw new SnapshotInvalidException("unexpected or unsafe snapshot entry: " + name);
                    }
                    seen.add(name);
                }
                if (!seen.equals(expected)) {
                    throw new SnapshotInvalidException("snapshot has missing declared files");
                }
            }
            for (int i = 0; i < md.partCount(); i++) {
                String part = partName(i);
                totalBytes += copyBounded(source.resolve(part), stage.resolve(part),
                        Math.min(MAX_FILE_BYTES, MAX_BUNDLE_BYTES - totalBytes));
            }
            BundleValidation validation = validateBundle(stage, scopeKey);
            long totalResources = validation.resources();
            long totalRelations = validation.relations();
            String fingerprint = fingerprint(stage, md, dataSourceId, scopeKey);
            String snapshotId = "snap-" + fingerprint;
            Path target = location(snapshotId);
            Files.writeString(stage.resolve(FINGERPRINT), fingerprint, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE_NEW);
            mapper.writeValue(stage.resolve(SOURCE_PROOF).toFile(), new SourceProof(dataSourceId, scopeKey,"resource-hash-v2"));
            // Serialize publication across instances within this JVM and processes sharing the store.
            synchronized (PUBLICATION_MONITOR) {
                try (FileChannel channel = FileChannel.open(root.resolve(".publish.lock"),
                        StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                     FileLock ignored = channel.lock()) {
                    if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                        if (!exists(snapshotId) || !fingerprint.equals(readFingerprint(target))
                                || !fingerprint.equals(fingerprint(target, readMetadata(target), dataSourceId, scopeKey))) {
                            throw new SnapshotInvalidException("existing snapshot is inconsistent");
                        }
                        // Idempotent publication deliberately never rewrites an existing snapshot.
                    } else {
                        Files.move(stage, target, StandardCopyOption.ATOMIC_MOVE);
                        stage = null;
                    }
                }
            }
            return SnapshotMeta.ready(snapshotId, runId, dataSourceId, scopeKey, target.toString(),
                    fingerprint, totalResources, totalRelations);
        } catch (IOException e) {
            throw new SnapshotInvalidException("snapshot publication failed", e);
        } finally {
            if (stage != null) {
                try {
                    removeTree(stage);
                } catch (UncheckedIOException cleanupError) {
                    LOG.log(System.Logger.Level.WARNING, "uncommitted snapshot cleanup failed", cleanupError);
                }
            }
        }
    }

    @Override
    public Iterator<ExternalResource> resources(String snapshotId) {
        return openResources(snapshotId);
    }

    @Override
    public SnapshotStore.ResourceCursor openResources(String snapshotId) {
        Path dir = location(snapshotId);
        Metadata md = verifyPublished(snapshotId, dir);
        var sorted = new ExternalResourceSorter(mapper).sort(dir,md.partCount(),md.recordCount());
        try {
            // The sort has its own private spool; a final digest check prevents returning
            // records copied from a concurrently modified committed snapshot.
            verifyPublished(snapshotId,dir);
            return sorted.cursor();
        } catch(RuntimeException failure) {
            sorted.close();
            throw failure;
        }
    }

    @Override
    public boolean exists(String snapshotId) {
        if (snapshotId == null) {
            return false;
        }
        Path dir = location(snapshotId);
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        // Corruption is an error, not "missing"; callers must never silently rebaseline.
        verifyPublished(snapshotId, dir);
        return true;
    }

    @Override
    public Path location(String snapshotId) {
        // Existing catalog IDs may be non-ASCII. Allow only safe single path segments;
        // old content must then pass an explicit migration preflight, never become NEW.
        if (snapshotId == null || snapshotId.isBlank() || snapshotId.length() > 128
                || snapshotId.startsWith(".") || snapshotId.contains("/") || snapshotId.contains("\\")
                || snapshotId.contains(":") || snapshotId.chars().anyMatch(Character::isISOControl)) {
            throw new SnapshotInvalidException("invalid snapshot identifier");
        }
        Path result = root.resolve(snapshotId).normalize();
        if (!root.equals(result.getParent())) {
            throw new SnapshotInvalidException("invalid snapshot identifier");
        }
        return result;
    }

    private Metadata verifyPublished(String snapshotId, Path dir) {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            throw new SnapshotInvalidException("snapshot not committed");
        }
        if (!NEW_ID.matcher(snapshotId).matches()) {
            throw new SnapshotInvalidException("legacy snapshot requires explicit scoped migration before use");
        }
        try {
            String stored = readFingerprint(dir);
            Path proofPath = dir.resolve(SOURCE_PROOF);
            if (!Files.isRegularFile(proofPath, LinkOption.NOFOLLOW_LINKS)) {
                throw new SnapshotInvalidException("snapshot source proof missing; explicit migration or restore required");
            }
            SourceProof proof = mapper.readValue(proofPath.toFile(), SourceProof.class);
            Metadata md = readMetadata(dir);
            if(proof==null || !"resource-hash-v2".equals(proof.hashVersion()))
                throw new SnapshotInvalidException("legacy canonical hash version requires explicit migration or rebaseline");
            if (blank(proof.dataSourceId()) || blank(proof.scopeKey())
                    || !proof.scopeKey().equals(md.scopeKey())) {
                throw new SnapshotInvalidException("snapshot source proof differs from manifest");
            }
            String actual = fingerprint(dir, md, proof.dataSourceId(), proof.scopeKey());
            if (stored == null || !stored.equals(actual) || !snapshotId.equals("snap-" + actual)) {
                throw new SnapshotInvalidException("published snapshot digest mismatch");
            }
            // Stream part by part for the count; this verifies count independently of the manifest.
            long records = new ExternalResourceSorter(mapper).count(dir,md.partCount());
            if (records != md.recordCount()) {
                throw new SnapshotInvalidException("published snapshot recordCount mismatch");
            }
            return md;
        } catch (IOException e) {
            throw new SnapshotInvalidException("cannot verify published snapshot", e);
        }
    }

    @Override
    public void delete(String snapshotId) {
        Path dir = location(snapshotId);
        synchronized (PUBLICATION_MONITOR) {
            if (!Files.isDirectory(root)) {
                return;
            }
            try (FileChannel channel = FileChannel.open(root.resolve(".publish.lock"),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                 FileLock ignored = channel.lock()) {
                removeTree(dir);
            } catch (IOException e) {
                throw new UncheckedIOException("snapshot deletion failed", e);
            }
        }
    }

    /** Strict legacy fixture bundle validation before drop publication; does not write to the store. */
    public static Metadata validateRawBundle(Path path) {
        LocalSnapshotStore validator = new LocalSnapshotStore(path);
        return validator.validateBundle(path.toAbsolutePath().normalize(), null).metadata();
    }

    private BundleValidation validateBundle(Path dir, String requestedScope) {
        Metadata md = readMetadata(dir);
        if (requestedScope != null && !requestedScope.equals(md.scopeKey())) {
            throw new SnapshotInvalidException("metadata scope does not match requested scope");
        }
        Set<String> expected = new HashSet<>();
        expected.add(METADATA);
        for (int i = 0; i < md.partCount(); i++) {
            expected.add(partName(i));
        }
        long actualBytes = 0;
        try (Stream<Path> files = Files.list(dir)) {
            Iterator<Path> it = files.iterator();
            while (it.hasNext()) {
                Path p = it.next();
                if (!expected.remove(p.getFileName().toString())
                        || !Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                    throw new SnapshotInvalidException("unexpected or unsafe snapshot entry");
                }
                long size = Files.size(p);
                if (size > MAX_FILE_BYTES || size > MAX_BUNDLE_BYTES - actualBytes) {
                    throw new SnapshotInvalidException("snapshot file or bundle exceeds size limit");
                }
                actualBytes += size;
            }
        } catch (IOException e) {
            throw new SnapshotInvalidException("unable to validate bundle files", e);
        }
        if (!expected.isEmpty()) {
            throw new SnapshotInvalidException("snapshot has missing declared files");
        }
        try (var sorted=new ExternalResourceSorter(mapper).sort(dir,md.partCount(),md.recordCount())) {
            return new BundleValidation(md,sorted.resourceCount(),sorted.relationCount());
        }
    }

    private Metadata readMetadata(Path dir) {
        Path mdPath = dir.resolve(METADATA);
        if (!Files.isRegularFile(mdPath, LinkOption.NOFOLLOW_LINKS)) {
            throw new SnapshotInvalidException("missing metadata.json");
        }
        try {
            JsonNode node = mapper.readTree(mdPath.toFile());
            if (node == null || !node.isObject()
                    || !node.path("batchId").isTextual() || blank(node.path("batchId").asText())
                    || !node.path("scopeKey").isTextual() || !ExtractionScope.isCanonical(node.path("scopeKey").asText())
                    || !node.path("partCount").isIntegralNumber() || !node.path("partCount").canConvertToInt()
                    || !node.path("recordCount").isIntegralNumber() || !node.path("recordCount").canConvertToLong()) {
                throw new SnapshotInvalidException("metadata fields are missing or invalid");
            }
            if(node.has("schemaVersion") && (!node.path("schemaVersion").isIntegralNumber()
                    || !node.path("schemaVersion").canConvertToInt() || node.path("schemaVersion").intValue()!=1)) {
                throw new SnapshotInvalidException("authoritative schema requires configured trusted adapter; fixture accepts v1 only");
            }
            int parts = node.path("partCount").intValue();
            long count = node.path("recordCount").longValue();
            if (parts < 0 || parts > MAX_PARTS || count < 0) {
                throw new SnapshotInvalidException("metadata counts outside accepted bounds");
            }
            return new Metadata(node.path("batchId").asText(), node.path("scopeKey").asText(), count, parts);
        } catch (IOException e) {
            throw new SnapshotInvalidException("invalid metadata.json", e);
        }
    }

    private static String partName(int index) {
        return PART_PREFIX + index + ".json";
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static long copyBounded(Path src, Path dest, long limit) throws IOException {
        if (!Files.isRegularFile(src, LinkOption.NOFOLLOW_LINKS) || limit < 0) {
            throw new SnapshotInvalidException("invalid or oversized snapshot file");
        }
        try (InputStream in = Files.newInputStream(src, LinkOption.NOFOLLOW_LINKS);
             var out = Files.newOutputStream(dest, StandardOpenOption.CREATE_NEW)) {
            byte[] buffer = new byte[8192];
            long count = 0;
            int n;
            while ((n = in.read(buffer)) != -1) {
                count += n;
                if (count > limit) {
                    throw new SnapshotInvalidException("snapshot file or bundle exceeds size limit");
                }
                out.write(buffer, 0, n);
            }
            return count;
        }
    }

    private String fingerprint(Path dir, Metadata md, String source, String scope) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            updateString(digest, "eda-snapshot-local-v3/resource-hash-v2");
            updateString(digest, source);
            updateString(digest, scope);
            updateFile(digest, dir.resolve(METADATA));
            for (int i = 0; i < md.partCount(); i++) {
                updateFile(digest, dir.resolve(partName(i)));
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static void updateString(MessageDigest digest, String value) {
        try {
            ByteBuffer bytes=StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(value));
            digest.update(ByteBuffer.allocate(Long.BYTES).putLong(bytes.remaining()).array());
            digest.update(bytes);
        }catch(CharacterCodingException invalid){throw new SnapshotInvalidException("invalid Unicode scalar",invalid);}
    }

    private static void updateFile(MessageDigest digest, Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new SnapshotInvalidException("unsafe snapshot file");
        }
        updateString(digest, file.getFileName().toString());
        long expectedSize = Files.size(file);
        digest.update(ByteBuffer.allocate(Long.BYTES).putLong(expectedSize).array());
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[8192];
            long size = 0;
            int n;
            while ((n = in.read(buffer)) != -1) {
                digest.update(buffer, 0, n);
                size += n;
            }
            if (size != expectedSize) {
                throw new SnapshotInvalidException("snapshot changed while hashing");
            }
        }
    }

    private static String readFingerprint(Path dir) throws IOException {
        Path file = dir.resolve(FINGERPRINT);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        return Files.readString(file, StandardCharsets.UTF_8).trim();
    }

    private static void removeTree(Path dir) {
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("snapshot cleanup failed", e);
        }
    }

    private record SourceProof(String dataSourceId, String scopeKey,String hashVersion) {}
    private record BundleValidation(Metadata metadata, long resources, long relations) {}
    public record Metadata(String batchId, String scopeKey, long recordCount, int partCount) {}
}
