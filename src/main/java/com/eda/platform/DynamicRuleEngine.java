package com.eda.platform;

import com.eda.exception.EdaException;
import com.eda.platform.PlatformModels.MappingResult;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Shared deterministic evaluator & validator for low-code MAPPING and RELATION rules.
 *
 * <p>Preview and production execution both call these exact methods, guaranteeing parity.
 * Strictly limited to safe 1->1 path lookup, trim, dictionary mapping, type checks, and
 * field equality matching (no arbitrary scripting or external calls).
 */
public final class DynamicRuleEngine {

    private DynamicRuleEngine() {}

    public record FieldRule(
            String from,
            String to,
            String type, // string / integer
            boolean required,
            boolean trim,
            Map<String, String> dictionary) {}

    public record MappingDef(String targetType, List<FieldRule> fields) {}

    public record RelationDef(
            String fromType,
            String toType,
            String relationType,
            String cardinality, // 1:N
            String matchFromField,
            String matchToField,
            List<String> excludeMatchValues) {}

    public static final MappingDef DEFAULT_REQ_MAPPING =
            new MappingDef(
                    "REQUIREMENT",
                    List.of(
                            new FieldRule("id", "externalId", "string", true, false, Map.of()),
                            new FieldRule("project", "project", "string", true, false, Map.of()),
                            new FieldRule("code", "code", "string", true, true, Map.of()),
                            new FieldRule("title", "title", "string", true, false, Map.of())));

    public static final MappingDef DEFAULT_TASK_MAPPING =
            new MappingDef(
                    "TASK",
                    List.of(
                            new FieldRule("id", "externalId", "string", true, false, Map.of()),
                            new FieldRule("project", "project", "string", true, false, Map.of()),
                            new FieldRule("reqRef", "reqRef", "string", false, true, Map.of()),
                            new FieldRule(
                                    "state",
                                    "status",
                                    "string",
                                    true,
                                    true,
                                    Map.of("open", "PENDING", "closed", "DONE"))));

    public static final RelationDef DEFAULT_RELATION_DEF =
            new RelationDef(
                    "REQUIREMENT",
                    "TASK",
                    "IMPLEMENTED_BY",
                    "1:N",
                    "code",
                    "reqRef",
                    List.of());

    public static MappingDef parseMapping(String json) {
        try {
            MappingDef def = CanonicalJson.mapper().readValue(json, MappingDef.class);
            validateMapping(def);
            return def;
        } catch (EdaException e) {
            throw e;
        } catch (Exception e) {
            throw new EdaException("invalid MAPPING rule JSON: " + e.getMessage(), e);
        }
    }

    public static RelationDef parseRelation(String json) {
        try {
            RelationDef def = CanonicalJson.mapper().readValue(json, RelationDef.class);
            validateRelation(def);
            return def;
        } catch (EdaException e) {
            throw e;
        } catch (Exception e) {
            throw new EdaException("invalid RELATION rule JSON: " + e.getMessage(), e);
        }
    }

    public static void validateMapping(MappingDef def) {
        if (def == null || isBlank(def.targetType()) || def.fields() == null || def.fields().isEmpty()) {
            throw new EdaException("mapping rule requires targetType and non-empty fields");
        }
        Set<String> targets = new HashSet<>();
        for (FieldRule f : def.fields()) {
            if (isBlank(f.from()) || isBlank(f.to())) {
                throw new EdaException("field rule requires non-blank 'from' and 'to'");
            }
            if (!targets.add(f.to())) {
                throw new EdaException("duplicate target field in mapping rule: " + f.to());
            }
            String t = isBlank(f.type()) ? "string" : f.type().toLowerCase();
            if (!"string".equals(t) && !"integer".equals(t)) {
                throw new EdaException("unsupported field type '" + f.type() + "' for target " + f.to());
            }
        }
    }

    public static void validateRelation(RelationDef def) {
        if (def == null
                || isBlank(def.fromType())
                || isBlank(def.toType())
                || isBlank(def.relationType())
                || isBlank(def.matchFromField())
                || isBlank(def.matchToField())) {
            throw new EdaException("relation rule requires fromType, toType, relationType, matchFromField, matchToField");
        }
        if (!"1:N".equals(def.cardinality()) && !"1:1".equals(def.cardinality())) {
            throw new EdaException("unsupported cardinality: " + def.cardinality());
        }
    }

    public static MappingResult evalMapping(MappingDef def, JsonNode rawRow) {
        if (rawRow == null || !rawRow.isObject()) {
            return MappingResult.invalid("$", "object", String.valueOf(rawRow), "row must be JSON object");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (FieldRule f : def.fields()) {
            JsonNode node = SimpleMapper.path(rawRow, f.from());
            boolean missing = node == null || node.isMissingNode() || node.isNull();
            String expectedType = isBlank(f.type()) ? "string" : f.type().toLowerCase();

            if (missing) {
                if (f.required()) {
                    return MappingResult.invalid(
                            f.from(), expectedType, rawToken(node), "missing required field");
                }
                out.put(f.to(), null);
                continue;
            }

            if ("integer".equals(expectedType)) {
                if (!node.isIntegralNumber()) {
                    return MappingResult.invalid(
                            f.from(), "integer", node.toString(), "expected integer, got " + node.getNodeType().name().toLowerCase());
                }
                out.put(f.to(), node.longValue());
                continue;
            }

            // string type
            if (!node.isTextual()) {
                return MappingResult.invalid(
                        f.from(), "string", node.toString(), "expected string, got " + node.getNodeType().name().toLowerCase());
            }
            String value = f.trim() ? node.asText().trim() : node.asText();
            if (value.isEmpty()) {
                if (f.required()) {
                    return MappingResult.invalid(f.from(), "string", node.toString(), "required non-blank string");
                }
                out.put(f.to(), null);
                continue;
            }
            if (f.dictionary() != null && !f.dictionary().isEmpty()) {
                String mapped = f.dictionary().get(value);
                if (mapped == null) {
                    return MappingResult.invalid(
                            f.from(),
                            "enum" + f.dictionary().keySet(),
                            value,
                            "unknown dictionary value");
                }
                value = mapped;
            }
            out.put(f.to(), value);
        }
        return MappingResult.valid(out);
    }

    public static String extractField(String mappedJson, String fieldName) {
        if (isBlank(mappedJson) || isBlank(fieldName)) {
            return null;
        }
        try {
            JsonNode node = CanonicalJson.mapper().readTree(mappedJson).get(fieldName);
            if (node == null || node.isNull() || node.isMissingNode()) {
                return null;
            }
            String v = node.asText("").trim();
            return v.isEmpty() ? null : v;
        } catch (Exception e) {
            return null;
        }
    }

    public static boolean isExcludedMatchKey(RelationDef def, String key) {
        if (key == null || def.excludeMatchValues() == null || def.excludeMatchValues().isEmpty()) {
            return false;
        }
        return def.excludeMatchValues().stream().anyMatch(v -> v != null && v.trim().equals(key));
    }

    private static String rawToken(JsonNode node) {
        if (node == null || node.isMissingNode()) {
            return "<MISSING>";
        }
        if (node.isNull()) {
            return "<NULL>";
        }
        return node.toString();
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
