package com.eda.persistence.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.OffsetDateTime;

@Data
@TableName("extraction_checkpoint")
public class CheckpointEntity {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String dataSourceId;
    private String scopeKey;
    private String accessMode;
    private String checkpointType;
    private String position;
    private String lastSuccessSnapshotId;
    private String lastAttemptedSnapshotId;
    private Long lastRunId;
    private String status;
    private String errorMessage;
    private OffsetDateTime updatedAt;
}
