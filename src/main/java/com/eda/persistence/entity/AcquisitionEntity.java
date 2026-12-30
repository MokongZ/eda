package com.eda.persistence.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.OffsetDateTime;

@Data
@TableName("acquisition_request")
public class AcquisitionEntity {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String dataSourceId;
    private String scopeKey;
    private String triggerType;
    private String outcome;
    private Long runId;
    private String message;
    private String deliveryTargetId;
    private OffsetDateTime requestedAt;
}
