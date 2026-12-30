package com.eda.persistence.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

@Data
@TableName("external_change")
public class ChangeEntity {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long runId;
    private Integer deliveryPhase;
    private String subjectType;
    private String changeType;
    private String sourceSystem;
    private String sourceInstanceId;
    private String resourceType;
    private String containerKey;
    private String externalId;
    private String targetResourceType;
    private String targetExternalId;
    private String relationType;
    private String targetContainerKey;
    private String relationDirection;
    private String relationId;
    private String targetVersion;
    private String targetVisibility;
    private String beforeHash;
    private String afterHash;
    private String payloadRef;
}
