# EDA V5 R3 交付与验收记录（2026-12-30）

基线：MokongZ/eda main 3a3008971be56dd960f4899f6b3fbf0aee35387e。
本次为独立工作副本上的源码演进，未推送、未部署、未改动原 Mac 工程。ZIP 同时包含完整源码和可应用于该基线的补丁。

## 独立审查

- 设计 R1：3 High、5 Medium、1 Low；R2：1 High、1 Medium；R3 复审：0 High、0 Medium、0 Low，准入代码阶段。
- P1/P2：快照隔离、精确上传、生命周期保护、持久 FIFO lane、fencing、冻结计划、恢复、终态回执；逐轮修复并复审，高中问题清零。
- P3：有界扫描和排序、关系独立差分、批量变更、配额与清理；逐轮复审，高中问题清零。
- P4：API 最小权限、来源/范围/目标隔离、提交幂等、来源证明及规范化值契约；最终静态复审 0 High、0 Medium、0 Low。
- P4-D：依据 doors-demo 的真实 DXL 导出格式，增加严格 GBK TSV fixture 转换。首轮 1 High、2 Medium、1 Low；目录、scope_result 审计、字段长度及歧义说明修订后，独立静态复审 0 High、0 Medium、0 Low。

## 已实际运行的验证

- git diff --check：通过。
- 选定无外部依赖的核心 Java 逻辑在可用 JDK 21 下编译并运行 smoke：关系独立更新、null/empty 区分；合成 FULL receipt、metadata 篡改拒绝、私有不可变 staging、typed missing/null、decimal canonicalization、聚合/长度限制：通过。
- Maven 3.9.11 已准备；完整 Maven 依赖无法下载（云端网络策略拒绝 Maven Central），最后离线重试仍在依赖解析阶段失败。尚未运行完整 Java 17 编译、JUnit、Spring MVC、H2/PostgreSQL 集成与性能测试。测试代码存在不代表运行通过。
- DOORS 转换器使用公开给项目的既有模板契约与自造非敏感样本；未接入真实 DOORS，未连接 AirEdge SDK。不得将 fixture 结果视为生产成功。

## R3 历史验收门（P5 已调整平台定位）

1. 可访问项目依赖的 Java 17/Maven 环境：先运行 mvn test，再处理所有编译、单测和集成失败。确保 H2 与受控 PostgreSQL、模式迁移和回滚验证。
2. 通用平台 P5：用普通 CSV/HTTP source + file/SQLite target 做独立通用验证，不绑定厂商 SDK。实际 Java Spring 的 v2 注册、可靠接收、历史冻结恢复、持久请求幂等、完整快照差分和目标隔离 checkpoint 必须完成。原生 DELTA 游标需要另外证明权威覆盖、tombstone 及物化 lineage。
3. 可选厂商兼容：DOORS DXL/OSLC 和 AirEdge SDK 不再阻塞通用平台验收；需要时各自以经授权、非敏感样本独立验证，未验证不启用。历史 R3 设计中的指定厂商验收是历史背景，不是 P5 完成条件。
4. 生产安全门：端点完整幂等、跨进程存储协调和生产迁移、全局预算与 SLO、故障注入、受控基准。没有真实证据前，不启用业务写入。

**最新 P5 验收记录：** 见 [VALIDATION-P5.md](VALIDATION-P5.md)。同一通用参考 planner 已实测 CSV / 鉴权 HTTP 两种输入和原子文件 / SQLite HTTP 两种目标；目标独立 checkpoint、重放、实际终态 reopen、丢回复和文件故障恢复有独立参考测试。H/M 静态复审清零不等于实际应用验收。现有 Spring fixture 应用未接入 P5，精确基线 f29cd872955326e9ca0c0b1d45e7c3486457821b 的完整 JDK17/Maven、H2 和真实 PostgreSQL/JDBC 仍未验证。所有 P5 新增样本为普通合成库存，无厂商 SDK 或真实业务数据。

参阅 README.md、EDA-V5-R3-design.md 与 doors-dxl-fixture.md。


**P6 最新状态：** [P6 应用接线与 P7–P13产品化规划](EDA-V5-P6-PRODUCTIZATION.md)。P5旧记录作为历史背景保留。P6默认关闭的应用入口、持久预约与原子冻结已编码；49 Python及236 Java参考检查、12 golden通过，不表示实际Spring/Pg完成；完整Java17 Maven、实际Pg请求服务和Spring HTTP端到端验收仍开放。


**最新 P6–P13阶段检查点：** [产品化范围、验证及仍待实施/实测的门](EDA-V5-P7-P13-CHECKPOINT.md)。此前P5/P6记录为历史证据，不代表后续全部功能已真实运行。

## Gate 13 本地复验

[运行配置、恢复流程和 PostgreSQL 验收记录](GATE-13-HARDENING.md)更新了本交付包中早期未执行的本地验证状态。

## 第一阶段架构重整（2026-12-31）

见 [第一阶段产品架构重整规格说明](STAGE-1-ARCHITECTURE.md)：完成统一配置中心（`/api/control/**`）、新旧执行引擎统一入口（`ExecutionPort`：`drop` + `platform-v2`）、Vue 3 + TypeScript 控制台（`frontend/` → `/console/index.html`）与本机 PostgreSQL 17 + Playwright 回归验证。生产默认关闭状态保持不变。

## 第二阶段无代码业务闭环 MVP（2026-12-31）

见 [第二阶段 MVP 规格与验收说明](STAGE-2-MVP.md)：完成受控 PostgreSQL JDBC / REST JSON 动态数据源、连接测试、元数据发现、业务模型与可视化字段映射、标准数据层落盘、跨系统业务关联物化、定时调度去重、开放数据查询服务（`/api/data/**`）以及真实 Chrome + Spring Boot + PostgreSQL 17 全流程无代码闭环验收。生产默认关闭状态保持不变。
