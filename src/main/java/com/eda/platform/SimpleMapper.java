package com.eda.platform;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Minimal 1->1 field mapper supporting nested path lookup, trim, dictionary mapping, required and
 * type checks (distinguishing MISSING / NULL / blank string).
 */
public final class SimpleMapper {

    private static final Map<String, String> TASK_STATUS_DICT =
            Map.of("open", "PENDING", "closed", "DONE");

    private SimpleMapper() {}

    public static PlatformModels.MappingResult mapRequirement(JsonNode row) {
        if (row == null || !row.isObject()) {
            return PlatformModels.MappingResult.invalid("$", "object", String.valueOf(row), "row must be JSON object");
        }
        JsonNode idNode = path(row, "id");
        if (!isNonBlankString(idNode)) {
            return PlatformModels.MappingResult.invalid("id", "string", raw(idNode), "required non-blank string");
        }
        JsonNode projectNode = path(row, "project");
        if (!isNonBlankString(projectNode)) {
            return PlatformModels.MappingResult.invalid("project", "string", raw(projectNode), "required non-blank string");
        }
        JsonNode codeNode = path(row, "code");
        if (!isNonBlankString(codeNode)) {
            return PlatformModels.MappingResult.invalid("code", "string", raw(codeNode), "required non-blank string");
        }
        JsonNode titleNode = path(row, "title");
        if (titleNode == null || titleNode.isMissingNode() || titleNode.isNull()) {
            return PlatformModels.MappingResult.invalid("title", "string", raw(titleNode), "missing required field");
        }
        if (!titleNode.isTextual()) {
            return PlatformModels.MappingResult.invalid(
                    "title", "string", titleNode.toString(), "expected string, got " + titleNode.getNodeType().name().toLowerCase());
        }

        Map<String, Object> mapped = new LinkedHashMap<>();
        mapped.put("externalId", idNode.asText());
        mapped.put("project", projectNode.asText());
        mapped.put("code", codeNode.asText().trim());
        mapped.put("title", titleNode.asText());
        return PlatformModels.MappingResult.valid(mapped);
    }

    public static PlatformModels.MappingResult mapTask(JsonNode eventTask) {
        if (eventTask == null || !eventTask.isObject()) {
            return PlatformModels.MappingResult.invalid("task", "object", String.valueOf(eventTask), "task must be JSON object");
        }
        JsonNode idNode = path(eventTask, "id");
        if (!isNonBlankString(idNode)) {
            return PlatformModels.MappingResult.invalid("task.id", "string", raw(idNode), "required non-blank string");
        }
        JsonNode projectNode = path(eventTask, "project");
        if (!isNonBlankString(projectNode)) {
            return PlatformModels.MappingResult.invalid("task.project", "string", raw(projectNode), "required non-blank string");
        }
        JsonNode reqRefNode = path(eventTask, "reqRef");
        String reqRef = null;
        if (reqRefNode != null && !reqRefNode.isMissingNode() && !reqRefNode.isNull()) {
            if (!reqRefNode.isTextual()) {
                return PlatformModels.MappingResult.invalid("task.reqRef", "string", reqRefNode.toString(), "expected string");
            }
            String trimmed = reqRefNode.asText().trim();
            reqRef = trimmed.isEmpty() ? null : trimmed;
        }
        JsonNode stateNode = path(eventTask, "state");
        if (!isNonBlankString(stateNode)) {
            return PlatformModels.MappingResult.invalid("task.state", "string", raw(stateNode), "required non-blank string");
        }
        String rawState = stateNode.asText().trim();
        String mappedStatus = TASK_STATUS_DICT.get(rawState);
        if (mappedStatus == null) {
            return PlatformModels.MappingResult.invalid(
                    "task.state", "enum(open,closed)", rawState, "unknown dictionary value");
        }

        Map<String, Object> mapped = new LinkedHashMap<>();
        mapped.put("externalId", idNode.asText());
        mapped.put("project", projectNode.asText());
        mapped.put("reqRef", reqRef);
        mapped.put("status", mappedStatus);
        return PlatformModels.MappingResult.valid(mapped);
    }

    public static JsonNode path(JsonNode root, String dotPath) {
        JsonNode cur = root;
        for (String seg : dotPath.split("\\.")) {
            if (cur == null || !cur.isObject()) {
                return null;
            }
            cur = cur.get(seg);
        }
        return cur;
    }

    private static boolean isNonBlankString(JsonNode node) {
        return node != null && node.isTextual() && !node.asText().isBlank();
    }

    private static String raw(JsonNode node) {
        if (node == null || node.isMissingNode()) {
            return "<MISSING>";
        }
        if (node.isNull()) {
            return "<NULL>";
        }
        return node.toString();
    }
}
