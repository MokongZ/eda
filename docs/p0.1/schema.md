# P0.1 数据库关系与约束

[阶段入口](README.md) · [P0 逻辑表](../p0/design.md)

以下是目标库的设计约束，不执行 DDL。P1 首批只迁移项目、来源、批次、收据、位置、执行及工作项。现有五张表保留，extraction_type 不能代替输入 kind。

```mermaid
erDiagram
  PROJECT ||--o{ SOURCE_INSTANCE : scopes
  SOURCE_INSTANCE ||--o{ ACQUISITION_PLAN : configures
  SOURCE_INSTANCE ||--o{ INGEST_BATCH : receives
  ACQUISITION_PLAN o|--o{ INGEST_BATCH : triggers
  INGEST_BATCH ||--o{ RAW_PART : contains
  RAW_PART ||--o{ RAW_RECORD : indexes
  INGEST_BATCH ||--o{ PROCESSING_RUN : executes
  INGEST_BATCH ||--o{ RECEIPT : accepts
  RAW_RECORD ||--o{ RECORD_BINDING : supplies
  SOURCE_OBJECT ||--o{ RECORD_BINDING : identifies
  SOURCE_OBJECT ||--o{ ENTITY_BINDING : maps
  ENTITY ||--o{ ENTITY_BINDING : identifies
  ENTITY ||--o{ ENTITY_VERSION : versions
  PROCESSING_RUN ||--o{ ENTITY_VERSION : produces
  ENTITY ||--o{ RELATION : origin
  ENTITY ||--o{ RELATION : target
  RELATION ||--o{ RELATION_VERSION : versions
  RELATION_VERSION ||--o{ EVIDENCE : supports
  RELATION ||--o{ DECISION : governs
  BASELINE ||--o{ BASELINE_ITEM : freezes
  SUBSCRIPTION ||--o{ DELIVERY_ATTEMPT : retries
```

## 键、字段与索引

业务表均有 id BIGINT 主键、project_id BIGINT、created_at TIMESTAMPTZ 和 UNIQUE(project_id,id)。外键必须包含 project_id，默认 RESTRICT。U 与 I 分别为项目内唯一键和查询索引。除标 ? 的列外均必填。可变头表附 row_version BIGINT 和 updated_at。Key 为 VARCHAR(128)，scope 为 VARCHAR(256)，外部 ID 为 VARCHAR(256)，digest 为 CHAR(64)，Ref 为 BIGINT 复合外键的 ID 分量。长载荷用不可变文件引用，结构化配置用规范化 JSON 文本。

| P1 表 | 核心列 | 约束与访问路径 |
| --- | --- | --- |
| project / membership | project.code Key，membership.user_key Key，role Key | project 是根表，仅其 code 全局唯一，成员 U(user_key,role) |
| source_instance | instance_key Key，connector_type Key，config_version Ref，credential_ref Key?，enabled BOOLEAN | U(instance_key)，凭证只存外部引用 |
| definition / definition_version | kind Key，name Key；definition_id Ref，number INT，body TEXT，digest | U(kind,name)，版本 U(definition_id,number)，正文不可更新 |
| acquisition_plan | instance_id Ref，scope，stream Key，channel Key，schedule Key?，definition_version Ref | I(instance_id,scope,stream)，计划和批次必须同实例 |
| ingest_batch | instance_id Ref，plan_id Ref?，scope，stream Key，batch_key Key，kind Key，digest，declared_count BIGINT，complete BOOLEAN，status Key，window_version Key? | U(instance_id,scope,stream,batch_key)，I(status,created_at)，数量非负 |
| raw_part / raw_record | batch_id Ref，ordinal INT，uri TEXT，digest，count BIGINT；part_id Ref，offset_no BIGINT，digest | U(batch_id,ordinal)，U(part_id,offset_no)，偏移为记录序号 |
| receipt | batch_id Ref，instance_id Ref，scope，stream Key，event_key Key，digest，outcome Key | U(instance_id,scope,stream,event_key)，同一复合外键约束来源与批次一致 |
| source_position | instance_id Ref，scope，stream Key，channel Key，received_cursor TEXT?，applied_cursor TEXT?，last_complete_id Ref? | U(instance_id,scope,stream,channel)，按 row_version 条件推进，完整基线限定同一来源分区 |
| processing_run | batch_id Ref，stage Key，attempt INT，manifest TEXT，status Key，predecessor_id Ref? | U(batch_id,stage,attempt)，I(status,created_at) |
| work_item | run_id Ref，stage Key，logical_key Key，status Key，next_at TIMESTAMPTZ，lease_until TIMESTAMPTZ?，lease_token BIGINT | U(stage,logical_key)，I(status,next_at)，I(status,lease_until) |

## 实体、关系与历史

- record_binding U(record_id,source_object_id,run_id) 和 entity_binding U(source_object_id,entity_id,run_id) 保存拆分、合并依据，替代 P0 草案中单一 entity_id 的假设。source_object 按来源六元组唯一，维护最新来源版本及墓碑。
- entity_version U(entity_id,seq)，实体头指向同一实体版本。relation U(type,from_id,to_id)，按两个方向建索引。relation_version U(relation_id,seq) 记录生效与失效区间，evidence 关联不可变关系版本、规则版本及两端实体版本。
- 1:N 有效关系用独立占位表 U(type,to_id)，1:1 再约束 U(type,from_id)。仅在关系切换事务更新占位。裁决日志只追加，按受限端与序号查询。并发新建候选时递增匹配键版本，旧计算重排。
- 基线清单按类型拆分引用表，分别外键到实体版本、关系版本、配置版本和原始批次，禁止依赖无法校验的多态 ID。清理时先验证无有效引用，再登记待回收文件，提交后执行物理回收。投递尝试按 subscription_id、change_id、attempt 唯一，重试不改变 change_id。

## 迁移与回退

P1 接入版本化迁移工具后只保留一个 schema 初始化入口。先在副本核对存量表及索引、快照摘要、scope 长度和孤立引用，再建新表并回填 legacy_ref。按来源切换，失败暂停新写、保留批次、回切旧读入口，核对差异后恢复。禁止以删除历史表作为回退手段。

H2 与 PostgreSQL 均验证唯一约束、跨项目外键拒绝、重复投递、失败回滚。PostgreSQL 另测两个工作者抢租约、过期提交、多候选并发和大批次执行计划。避免用 H2 推断 PostgreSQL 行锁行为。P0.1 未在数据库中创建上述新表。
