# P0 总体设计决策

[验收与启动](README.md) · [接入与规则契约](contracts.md) · [页面走查](screens.md)

## 1. 系统边界

保留 Java 17、Spring Boot、MyBatis-Plus 模块化单体。首版单进程、数据库持久化工作队列、本地受控文件目录。管理页建议使用 Vue 3 + TypeScript，构建后与 API 同源部署，避免第一阶段引入跨域认证。H2 用于快速回归，PostgreSQL 15+ 用于试点。以下均为目标设计，不改变当前运行配置。

```mermaid
flowchart LR
  U[管理端] --> C[项目授权与配置版本]
  C --> T[调度与执行]
  T --> P[拉取连接器]
  P --> I[批次登记]
  W[推送入口或 ZIP] --> I
  I --> R[原始输入]
  R --> V[结构识别与质量检查]
  V --> M[映射与实体版本]
  V --> Q[异常隔离]
  Q --> V
  M --> L[双侧关系重算]
  L --> B[追溯与业务基线]
  M --> D[变更与交付记录]
  L --> D
  D --> X[消费者]
```

| 模块 | 负责的写入 | 与现有代码的衔接 |
| --- | --- | --- |
| 项目与控制台 | 项目成员、角色、发布记录、审计 | 在 web 入口和服务查询同时校验，不接受正文自报授权 |
| 来源与接入 | 实例、任务、批次、原始文件、接收游标 | 保留 DataSourceConnector，新增按类型注册的工厂及按实例创建的会话，旧 Bean 经适配器接入 |
| 元数据与处理 | 字段结构、标准模型、规则、执行、隔离项 | LocalSnapshotStore 继续保存标准快照，原始输入单独保存，SnapshotDiffDetector 只处理完整同范围有序集合 |
| 实体与关系 | 实体版本、来源绑定、匹配证据、人工决定 | ExternalResource 和 ExternalRelation 保持旧文件格式，跨实例关系用内部 ID 表示 |
| 追溯与交付 | 血缘、发布清单、订阅、各消费者确认 | 保留 DeliveryPort 接口，P4 将日志交付扩展为独立订阅工作项 |

控制台调用应用服务，各模块通过稳定 ID 和版本引用协作。配置层禁止直接调用外部数据源写操作。采集、映射、关联、分发分步提交。首版按项目和范围串行处理同一来源，跨来源关系以规则和项目为单位合并待重算任务。优先保证可恢复性，接受短暂的关系计算延迟，页面显示最后计算时间。

## 2. 领域与逻辑库表

以下为逻辑表草案，非生产 DDL。所有业务表携带 project_id、主键 id、UTC 创建时间。下表 U 表示项目内唯一键。跨表使用 (project_id, id) 复合引用，跨项目关系拒绝写入。版本、执行与历史只追加；可变指针用 version 乐观锁。字段路径、规则表达式、原始内容引用可用 JSON，身份、范围、状态、游标、时间与高频查询字段单独建列。

| 聚合与表 | 关键字段与约束 |
| --- | --- |
| project / membership | 项目稳定编码全局唯一。成员 U(user_id,role)，角色限定项目 |
| source_instance / acquisition_plan | U(instance_key)，connector_type、credential_ref、enabled。计划含 instance_id、scope、mode、schedule、active_version |
| ingest_batch / raw_part | U(instance_id,scope,stream,batch_id)，digest、kind、declared_count、complete、quality、cursor。分片 U(batch_id_fk,ordinal)，uri、digest、count |
| receipt / source_position | 事件 U(instance_id,scope,stream,event_id)，payload_digest、batch_id_fk。游标 U(instance_id,scope,stream,channel)，received_cursor、applied_cursor、last_complete_id |
| definition / definition_version | 类型含来源结构、目标模型、关系类型、映射、质量、关联、出站。U(kind,name)，版本 U(definition_id,number)，body、digest、published_by。字段有独立稳定 field_id |
| processing_run / work_item | batch_id_fk、stage、attempt、version_manifest、status、error_ref。工作项 U(stage,logical_key)，next_at、lease_until、lease_token，按状态和时间索引 |
| source_object / entity / entity_version | 来源身份按契约唯一，保存 revision 和 entity_id。实体 current_version_id，版本 U(entity_id,seq)，model_version、payload、run_id、deleted。按模型与规范化匹配键索引 |
| match_key / relation / evidence | 匹配键按 rule_version、side、normalized_value、entity_id 索引。有效边按 type、from_id、to_id 唯一，双向索引。证据含规则版本、两端实体版本、run_id、有效区间 |
| decision / relation_version | 记录锁定、排除、撤销、操作者、原因。关系版本保存有效区间、两端引用和证据集，基数限制在同一端点锁内复核 |
| issue / lineage | 问题含 run_id、raw_ref、field_id、reason、resolution。血缘含 input_ref、output_ref、run_id、field_path，按输入和输出分别索引 |
| baseline / baseline_item | 清单含状态、采集时间窗、质量摘要。U(baseline_id,kind,version_ref)，引用来源、规则、实体、关系和人工决定，发布后冻结 |
| subscription / delivery_attempt | 授权范围、契约版本、确认位置。U(subscription_id,change_id,attempt)，跨重试保持同一幂等键 |
| audit_event | actor、action、subject、before_ref、after_ref、trace_id。禁止明文密钥和完整原始载荷 |

### 写入边界与恢复

1. 推送先鉴权，流式写受限暂存目录，核对大小、分片与摘要，原子移入只读路径。数据库事务登记收据、批次和工作项，提交后才确认接收。文件成功但事务失败时，按无引用清单排查孤立文件。
2. 任务领取使用版本条件更新和租约，提交时核对租约令牌，过期工作者不得提交。事务外执行网络调用。每页持久化后才保存恢复点；断页重取需满足幂等约束。
3. 按批次暂存映射结果，校验完成后在事务内切换可见版本、推进适用游标、写变更与后续工作项。隔离行不覆盖最后有效值，未完整批次禁止差集删除。失败回滚本步骤，历史批次不重新抓取。
4. 关联执行读取两侧固定版本，提交前若版本变化则重新排队。关系与证据同事务提交。订阅按至少一次投递，消费者按稳定 change_id 去重。回滚规则另起执行记录，已发送变化通过补偿事件处理。
5. 发布基线使用一致读收集版本引用并核对来源、权限、质量与允许时间偏差。缺项只保存草稿。清理前核查引用，避免物理删除影响复现。

### 兼容迁移

现有 schema.sql 的 extraction_run、snapshot、extraction_checkpoint、external_change、acquisition_request 保留。P1 先在副本演练增量建表，建立 legacy_ref(project_id,kind,old_id,new_id) 唯一映射。历史记录按管理员确认的来源归属绑定项目，未知归属隔离。旧快照无原始载荷时标为仅可从标准快照重放，不虚构血缘。旧 scope 长度存在 256/512 差异，超限需报告，禁止静默截断。

切换前核对表行数、快照摘要、成功检查点和 API 样例。按实例切换且同时只允许一条写入路径。失败时暂停接收、保留新增批次及游标，恢复旧读路径并核对增量后再恢复写入。旧 API 保持成功响应结构，新增管理接口版本化。P0 不执行数据库迁移。

## 3. 权限与运行约束

实施人员可编辑草稿与预览，发布者可发布及回滚，运维可重试与诊断，业务人员按授权查看并裁决，消费者只读获批字段。读取关系需两端可见。凭证写入后只返回引用，导出、错误和预览均脱敏。按实例限制并发、大小、超时及队列深度；过载时推送返回 429，拉取延迟调度。监控接收延迟、积压、隔离量、未匹配量、失败次数及交付滞后。具体容量目标由 P4 试点实测确定。
