package com.eda.persistence.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.OffsetDateTime;

@Data
@TableName("snapshot")
public class SnapshotEntity {
    @TableId(type = IdType.INPUT)
    private String snapshotId;
    private Long runId;
    private String dataSourceId;
    private String scopeKey;
    private String status;
    private String storageLocation;
    private String checksum;
    private Long resourceCount;
    private Long relationCount;
    private String sourceVersion;
    private OffsetDateTime createdAt;
    private OffsetDateTime completedAt;
}
