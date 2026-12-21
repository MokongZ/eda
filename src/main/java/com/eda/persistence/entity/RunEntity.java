package com.eda.persistence.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.OffsetDateTime;

@Data
@TableName("extraction_run")
public class RunEntity {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String dataSourceId;
    private String scopeKey;
    private String extractionType;
    private String triggerType;
    private String snapshotId;
    private String previousSnapshotId;
    private OffsetDateTime startedAt;
    private OffsetDateTime finishedAt;
    private String status;
    private Long recordsCreated;
    private Long recordsUpdated;
    private Long recordsDeleted;
    private String errorMessage;
}
