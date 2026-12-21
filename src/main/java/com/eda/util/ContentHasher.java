package com.eda.util;

import com.eda.domain.model.ExternalRelation;
import com.eda.domain.model.ExternalResource;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Deterministic SHA-256 content hash for {@link ExternalResource}.
 *
 * <p>Canonical fields included: resourceType, title, content, parentExternalId, deleted, sorted
 * attributes, and sorted relations. Timestamps (createdAt / lastModifiedAt) are intentionally
 * excluded so metadata-only touches do not trigger spurious UPDATE events.
 */
public final class ContentHasher {

    private ContentHasher() {}

    public static String hash(ExternalResource r) {
        StringBuilder sb = new StringBuilder(256);
        appendField(sb, "type", r.resourceType());
        appendField(sb, "title", r.title());
        appendField(sb, "content", r.content());
        appendField(sb, "parent", r.parentExternalId());
        appendField(sb, "deleted", String.valueOf(r.deleted()));

        if (r.attributes() != null && !r.attributes().isEmpty()) {
            Map<String, String> sorted = new TreeMap<>(r.attributes());
            for (Map.Entry<String, String> e : sorted.entrySet()) {
                appendField(sb, "attr:" + e.getKey(), e.getValue());
            }
        }

        if (r.relations() != null && !r.relations().isEmpty()) {
            List<ExternalRelation> sorted =
                    r.relations().stream()
                            .sorted(
                                    Comparator.comparing((ExternalRelation l) -> safe(l.direction()))
                                            .thenComparing(l -> safe(l.relationType()))
                                            .thenComparing(l -> safe(l.targetContainerKey()))
                                            .thenComparing(l -> safe(l.targetExternalId()))
                                            .thenComparing(l -> safe(l.targetVersion())))
                            .toList();
            for (ExternalRelation rel : sorted) {
                appendField(
                        sb,
                        "rel",
                        safe(rel.direction())
                                + "|"
                                + safe(rel.relationType())
                                + "|"
                                + safe(rel.targetContainerKey())
                                + "|"
                                + safe(rel.targetExternalId())
                                + "|"
                                + safe(rel.targetVersion()));
            }
        }
        return sha256(sb.toString());
    }

    private static void appendField(StringBuilder sb, String key, String value) {
        sb.append(key).append('=').append(value == null ? "" : value).append('\u001E');
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    private static String sha256(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
