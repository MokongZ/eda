package com.eda.platform;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Minimal domain DTOs for the EDA vertical slice (ingest, mapping, linking, trace). */
public final class PlatformModels {

    private PlatformModels() {}

    public record Instance(
            Long id,
            String instanceKey,
            String projectCode,
            String connectorType,
            String baseUrl,
            String scopeKey,
            String streamKey,
            boolean enabled,
            Instant createdAt) {}

    public record CreateInstanceReq(
            String instanceKey,
            String projectCode,
            String connectorType,
            String baseUrl,
            String scopeKey,
            String streamKey) {}

    public record Batch(
            Long id,
            String projectCode,
            String instanceKey,
            String scopeKey,
            String streamKey,
            String batchKey,
            String kind,
            String channel,
            String windowVersion,
            long declaredCount,
            long validCount,
            long issueCount,
            boolean complete,
            String digest,
            String status,
            String errorMessage,
            Instant createdAt) {}

    public record Receipt(
            Long id,
            String projectCode,
            String instanceKey,
            String scopeKey,
            String streamKey,
            String eventId,
            Long revision,
            String digest,
            String outcome,
            Long batchId,
            String message,
            Instant createdAt) {}

    public record Entity(
            Long id,
            String projectCode,
            String entityType,
            String instanceKey,
            String scopeKey,
            String streamKey,
            String containerKey,
            String externalId,
            String code,
            String title,
            String reqRef,
            String status,
            Long sourceRevision,
            String sourceVersion,
            Long batchId,
            String rawJson,
            String mappedJson,
            boolean deleted,
            int versionSeq,
            Instant updatedAt) {}

    public record QualityIssue(
            Long id,
            String projectCode,
            Long batchId,
            String instanceKey,
            String recordRef,
            String fieldPath,
            String expectedType,
            String actualValue,
            String reason,
            String status,
            String rawJson,
            Instant createdAt) {}

    public record RelationRule(
            Long id,
            String projectCode,
            String ruleKey,
            String name,
            String fromType,
            String toType,
            String relationType,
            String cardinality,
            String matchFromField,
            String matchToField,
            String version,
            boolean active) {}

    public record RelationView(
            Long id,
            String projectCode,
            String relationType,
            Long fromEntityId,
            String fromExternalId,
            String fromCode,
            String fromTitle,
            Long toEntityId,
            String toExternalId,
            String toReqRef,
            String toStatus,
            String origin,
            String ruleKey,
            String ruleVersion,
            boolean active,
            Instant createdAt,
            Instant expiredAt) {}

    public record Decision(
            Long id,
            String projectCode,
            String relationType,
            Long toEntityId,
            Long fromEntityId,
            String decision,
            String actor,
            String reason,
            boolean active,
            Instant createdAt) {}

    public record DecisionReq(
            String projectCode,
            Long toEntityId,
            Long fromEntityId,
            String decision,
            String actor,
            String reason) {}

    public record CandidateGroup(
            Long toEntityId,
            String toExternalId,
            String reqRef,
            String toStatus,
            String linkState, // UNMATCHED / LINKED / CONFLICT / LOCKED
            Long lockedFromEntityId,
            List<CandidateOption> options) {}

    public record CandidateOption(
            Long fromEntityId,
            String fromExternalId,
            String code,
            String title,
            boolean excluded,
            boolean locked,
            boolean linked) {}

    public record TraceView(
            Entity entity,
            Batch sourceBatch,
            List<RelationView> outgoing,
            List<RelationView> incoming,
            List<Decision> decisions,
            CandidateGroup linkState) {}

    public record EventResult(String eventId, String outcome, String message, Long receiptId, Long entityId) {}

    public record PushResult(Long batchId, String status, List<EventResult> events) {}

    public record PullResult(
            Long batchId,
            String status,
            String windowVersion,
            long declaredCount,
            long validCount,
            long issueCount,
            String errorMessage) {}

    public record MappingResult(
            boolean ok,
            Map<String, Object> mapped,
            String fieldPath,
            String expectedType,
            String actualValue,
            String reason) {
        public static MappingResult valid(Map<String, Object> mapped) {
            return new MappingResult(true, mapped, null, null, null, null);
        }

        public static MappingResult invalid(
                String fieldPath, String expectedType, String actualValue, String reason) {
            return new MappingResult(false, null, fieldPath, expectedType, actualValue, reason);
        }
    }

    public record RuleDefinition(
            Long id,
            String projectCode,
            String kind, // MAPPING / RELATION
            String ruleKey, // req-map / task-map / req-by-task
            int versionNo,
            String versionLabel,
            String status, // DRAFT / PUBLISHED
            boolean active,
            String bodyJson,
            String digest,
            String basedOnVersion,
            String publishedBy,
            String note,
            Instant createdAt,
            Instant publishedAt) {}

    public record SaveRuleDraftReq(
            String projectCode,
            String kind,
            String ruleKey,
            String bodyJson,
            String note) {}

    public record PublishRuleReq(String actor, String note) {}

    public record PreviewMappingReq(String bodyJson, String sampleJson) {}

    public record PreviewMappingResp(boolean valid, String error, List<MappingResult> samples) {}

    public record PreviewRelationReq(String projectCode, String bodyJson) {}
}
