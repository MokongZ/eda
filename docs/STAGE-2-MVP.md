# EDA 第二阶段：ERP + PLM 无代码闭环 MVP 规格与验收说明

本文档对应 EDA 路线重排后的**第二阶段（首个真正可用的业务 MVP）**，实现了在统一控制面之上、无需修改业务代码即可在管理控制台页面完成的异构业务系统（PostgreSQL 数据库 + REST JSON 接口）数据接入、自动元数据发现、标准业务建模、可视化字段映射、跨系统业务关联、定时调度与开放数据查询服务。

---

## 1. 交付能力清单

1. **受控动态连接器与连接测试（`com.eda.mvp`）**
   - `EndpointGuard`：默认拒绝全部外部地址（空白名单 = 全拒），支持显式 `eda.mvp.allowed-endpoints` 主机/端口白名单（含 IPv6 `[::1]` 规范化）、解析 IP 分类反查与连接地址钉死（Pinning，防 DNS 重绑定 TOCTOU），硬阻断 `0.0.0.0/8`、云元数据网段（`169.254.0.0/16`、`::ffff:169.254.0.0/112`、`fd00:ec2::254`、CGNAT `100.64.0.0/10`、NAT64 `64:ff9b::/96`）与私网/ULA 未授权重绑定，以及命名凭据槽 `credentialRef` 解析（数据库不落盘明文密码，API 绝不回显凭据值，且非 `SOURCE_ADMIN` 不暴露服务端白名单与凭据槽清单）。
   - `PostgresJdbcSource`：仅接受结构化表/列参数（拒绝原始 JDBC URL 与任意 SQL），强制 `readOnly`、`SET TRANSACTION READ ONLY`、查询超时与行数上限，自动映射 SQL 标量类型至 `CanonicalTypedValue`。
   - `RestJsonSource`：仅允许 `GET`、禁止 3xx 重定向、4 MiB 响应流硬上限、256 字节路径上限、支持 RFC 6901 JSON Pointer 数组提取与复合主键提取。
2. **元数据自动发现与标准业务模型**
   - `POST /api/mvp/datasources/{id}/discover`：严格基于已发布版本快照（仅 `SOURCE_ADMIN` 可对尚未首次发布的新草稿采样）复用 `BusinessMetadataV1.discover` 输出字段类型、存在/显式 NULL/缺失统计。
   - `MvpModelService`（`/api/mvp/models/**`）：页面可视化定义版本化标准业务模型及强类型字段约束，底层编译为 `BusinessMetadataV1.Model`。
3. **可视化字段映射与统一管道自动装配**
   - `MvpMappingAssemblyService`（`/api/mvp/mappings/**`）：前端下拉表格化配置 `COPY / TRIM_ASCII / 类型转换 / DICTIONARY 枚举字典 / CONSTANT 常量` 及缺失/空值策略（零 JSON 手写，支持加载已有映射编辑），底层编译为 `LowCodeMappingV1` 并在线预览转换样本。
   - 单事务原子更新映射通道并在第一阶段 `PipelineCenter` 中注册/发布对应管道，通过 `MvpExecutionPort`（`engine = "mvp-v1"`）校验并发检查点序号（防旧快照回退覆盖）、原子执行双指针差分、更新平台标准数据表 `eda_canonical_record`、推进 `eda_mvp_checkpoint` 并记录不可变观测历史 `eda_mvp_observation_history`，同时支持未确认运行（`UNCONFIRMED`）的 `RESUME / RECONCILE / ABORT / CANCEL` 恢复闭环。
4. **跨系统业务关联与自动刷新**
   - `MvpAssociationService`（`/api/mvp/associations/**`）：基于已提交的标准模型快照、真实历史版本指纹与持久化历史校验器调用 `BusinessAssociation.evaluate`（诚实保持异步多源语义，不伪造硬件共同事务时钟），原子物化 `eda_association_snapshot` 与 `eda_association_edge`，并在任一侧管道同步完成后自动触发重算；当任一侧数据源或模型被停用或发生绑定漂移时自动进入 `QUARANTINED` 并清理失效关联边。
5. **受控定时调度与持久发生去重**
   - `MvpScheduleService`（`/api/mvp/schedules/{pipelineId}`）：要求配置人同时具备 `SOURCE_ADMIN + INGESTOR + OPERATOR`，基于 `BusinessTaskOccurrence.Schedule` 与 `eda_task_occurrence` 唯一键去重触发，每次执行前实时合并重验 `serviceActor` 令牌权限（权限收回时自动标记 `AUTH_REVOKED`）。
6. **开放业务数据与跨系统关联查询 API（`/api/data/**`）**
   - `GET /api/data/models`：按调用方授权目标过滤的已发布标准业务模型与有效数据源记录计数。
   - `GET /api/data/models/{modelId}/records`：支持 `(after, afterSourceId, afterScopeKey)` 复合游标无损分页与解码字段值全文检索的标准记录及批量关联计数。
   - `GET /api/data/models/{modelId}/record?recordId=...`（兼容路径形式 `/records/{recordId}`）：支持含 `/`、`%` 等特殊字符或复合主键的单实体标准属性 + 跨系统正向/反向关联对象聚合详情（**严格执行双侧数据源 Scope 的 `OBSERVER` 权限与在用发布态校验**）。
   - `GET /api/data/associations/{ruleId}/edges`：跨系统关联边分页查询。

---

## 2. 数据库迁移与安全开关

- PostgreSQL 独立迁移脚本：[V2-STAGE2-MVP-DRAFT.sql](file:///Users/jojo/Desktop/code/project/eda/docs/migrations/V2-STAGE2-MVP-DRAFT.sql)（在 `V2-STAGE1-CONTROL-DRAFT.sql` 之后执行；H2 开发模式已同步写入 `src/main/resources/db/schema.sql`）。
- 默认配置保持 `eda.mvp.enabled=false`、`eda.mvp.allowed-endpoints=[]`、`eda.mvp.scheduler-enabled=false`（Fail-Closed）。

---

## 3. 全链路自动化验收

通过 `verify_local_pg.py --live-browser` 一键运行 [Stage2MvpPgAcceptanceTest.java](file:///Users/jojo/Desktop/code/project/eda/src/test/java/com/eda/platform/Stage2MvpPgAcceptanceTest.java) 与 [mvp-live.spec.ts](file:///Users/jojo/Desktop/code/project/eda/frontend/tests/mvp-live.spec.ts)：
- 在独立临时 PostgreSQL 17 中建立 `erp_sim.erp_materials` 表，并启动本地鉴权 HTTP REST 服务模拟 PLM `/api/plm/parts`；
- 由真实无头 Chrome 浏览器在严格 CSP 下从零点击完成：新建 PG 与 REST 数据源 → 测试连接 → 发布 → 自动发现元数据 → 创建 `material` 与 `part` 两个标准模型 → 配置去空格、字符串转小数、状态码字典映射并预览装配管道 → 配置 60 秒定时调度并执行同步 → 创建 `1:N` 跨系统关联规则 → 在数据浏览器检索 `MAT-1001` 并核验转换后小数价格与关联的两条 PLM 零部件；
- 随后修改外部 ERP 表（改价、删行、加行），触发定时调度窗口验证单窗口幂等去重、增量标准层同步、关联自动刷新，以及单侧权限账号零越权泄露。
