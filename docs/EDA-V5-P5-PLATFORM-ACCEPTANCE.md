# EDA V5 P5：通用平台方向与分层验收

基线：`MokongZ/eda main f29cd872955326e9ca0c0b1d45e7c3486457821b`。本轮不修改原始工程、不推送、不部署。通用办公库存为唯一参考业务数据；DOORS 和 AirEdge 只属于可选厂商连接器，**不再作为平台验收前置条件**。

## 1. 核心定位

EDA 是独立数据获取、规范化、完整快照/差分、映射、可靠交付与审计平台，不是任何特定上下游产品的专用桥接器。源和目标分别实现稳定接口，平台只依赖已注册能力和版本化契约。一次抽取可产出受控、可复现的完整观测；缺少权威覆盖和一致性证明的源不允许将缺失记录推断为删除。

## 2. P5-A：可执行参考源和 API 验收

- **CSV 源**：同一次受控导出的 items/links CSV + manifest。严格文件集合、scope、revision、行数、SHA-256、字节/行/链接上限，固定字段映射、UTF-8、唯一身份和端点完整性。用不可变字节观测生成 EDA v1 ZIP，并再次验证规范化内容。
- **HTTP 源**：独立 SQLite 关系数据库一笔只读事务输出固定 scope 的单次有界 JSON 快照；版本历史保证 revision 不复用；认证、数值 loopback、固定路径、无代理重定向、绝对读写截止时间。真实 SQLite 外键，合成数据原子变更。
- **EDA 应用验收脚本**：启动全新的本地 EDA executable JAR、独立 H2 和工作目录、两不同 scope 的精确授权，不借助测试鉴权旁路。通过 `/api/drop` 的不可变 bundleRef 和确切 runId 串行提交，首轮 FULL、后续 INCREMENTAL（**实际含义是完整快照差分，不是源端 DELTA**）。上传响应不明确即停止核对，不自动重传。
- 验证精确资源/关系身份、hash、顺序、完整游标、统计、snapshotId/previousSnapshotId 链、无变化、仅关系变更、跨 scope 读写/操作拒绝、未认证拒绝、成功 run 不可重放。需要实际 Java 应用运行后才能判定此路径通过。
- 过渡路径仍是 R3 已有的 `offline-fixture-v1` 目标（摘要账本），因此不宣称权威源采集、真正 EDA 业务交付或多目标隔离。

## 3. P5-B1：独立事务目标参考实现

参考模块使用独立 SQLite business+ledger 数据库，直连 API 和鉴权 loopback HTTP 传输共享协议。**两种传输并非两个独立目标引擎**。严格的合成库存 item/relation schema 和键、旧值 hash、新值 payload、事件 ID、ordered batch digest 明确封装；入口将调用者对象冻结成有界规范字节。持久化 consumed/baseline 区分、lane/sequence/batch/epoch fencing，跨重启与并发可核对；apply 只暂存，finish 在同一事务内写业务表、外键检查、终态回执及推进 baseline，abort 清理未发布暂存并消费序号但不推进 baseline。序号、活数据、当前暂存均有硬上限。HTTP 双方校验绑定回执与认证，无自动重试。

参考消费者映射验证：Java EDA API 的 ChangeResp 不携带源 payload，因此只有在实际 finalized changes 与独立观测 hash/顺序完全一致，再验证变更身份一一映射后，才用原来固定的**合成源观测**建立参考目标事件并验证数据库结果。发生在 EDA SUCCEEDED **之后**，不属于 EDA 协调器内的真实交付，不能作为真实 EDA checkpoint 门。真实启动 JAR 时，CSV→EDA fixture→独立 SQLite direct，HTTP→EDA fixture→独立 SQLite HTTP；目标回执可核对终态。当前环境只实测了 Python 本地组件和映射单元，尚无真实 EDA Spring API→post-success 路径执行证据。

## 4. P5-B2：应用内部通用连接器与可靠交付设计

### 4.1 注册、计划与独立基线

- SourceRegistration / TargetRegistration / MappingVersion 由服务端注册并授权。稳定逻辑 ID、物理目标身份/partition、协议与 schema 版本、能力、凭据引用、不可变配置版本和固定 scope；不得让请求带入任意 URL/SQL/凭据。路由选择需要源和目标授权；已经冻结的 plan 不因配置修改换目标或映射。凭据轮换可以替换 secret 引用，但不能变更物理目标，执行时重新确认授权。
- 首先实现单 run 单目标。runPlan 持久化 source instance、scope、access mode、target ID/partition、connector/config/mapping version、effective extraction mode、source pinned revision/snapshot、prior successful mapped projection/snapshot。lane、target checkpoint、API 幂等域按 `(source,scope,accessMode,target)` 隔离。请求并发不能使一个 target 的失败、推进或回滚污染另一个 target。
- 平台的源 acquisition cursor/head 与目标 delivery baseline 不等同。原生 DELTA 只在明确能力和可验证边界时支持：源游标/头版本仅同一事务提交已证实完整的 immutable materialized FULL state（明确 tombstone/关系/scope 覆盖证据）；部分读、权限漂移、缺父版本或 lineage 不推进。串行或 CAS source head；落后的 target 从其独立成功投影向 pinned 新源状态演进，不允许旧 run 回退。
- 映射升级不能用新映射重新解释旧 source baseline。保留前一次成功的 mapped projection 及版本；本次按冻结 mapping 生成新投影，再比较两个目标投影；identity/schema 变化进入显式迁移或不破坏的 reconcile 策略。不同 lane 若可能写相同目标 key，必须物理 keyspace/partition 隔离，或由单一共享业务所有权/锁和数据库唯一约束控制；目标 old hash 绑定**实际映射 payload**，不是 source hash 的替代。

### 4.2 持久化 payload 与接收协议

- Diff 结果仅保留索引时不可视为可交付业务数据。在 arm 之前从 pinned previous/current snapshot 获取实际 canonical typed values、关系、旧新值；对 Source ContentHasher v2 验证，映射计划冻结，输出明确类型/版本的 canonical target payload。持久化有界的 byte payload、稳定 eventId、target old/new digest、mapping version、byte digest，按确定顺序构造 manifest。replay 只重用冻结字节，不能重新读取会漂移的源/映射。成功 mapped projection + target checkpoint + 合法 terminal receipt 必须同一平台本地确认事务提交。资源与关系的身份、顺序、typed missing/null、单条/批次/整 run 配额独立。
- Protocol v2 与现有 fixture v1 独立兼容。跨 Java/HTTP/JDBC 定义同一版本化规范编码、域分离的 UTF-8 length-delimited hash、正向/反向 golden vectors，不依赖 JSON 运行时默认排序或数字类型。Claim 绑定 source/scope/accessMode/物理 target/partition、lane/sequence/batch、epoch、ordered manifest、pinned baseline。Event payload digest 必须与实际落目标的 canonical mapped old/new 内容一致；接收端在事务内验证 fence 和完整 manifest。
- 接收端 staged apply 幂等、无部分可见，finish 才原子发布实际业务+terminal receipt+目标成功 baseline（数据库一笔事务或等价经过证明的机制）；terminal immutable、精确 identity/hash/baseline，查询回执处理 lost response。abort 仅允许未发布 staging，不可在部分不可回滚业务已提交时假冒取消。失败不得推进 EDA target checkpoint；target 已 finish 但 EDA 尚未确认时必须从同一 exact receipt 恢复。
- 最小实例：独立通用 HTTP 事务接收器与独立 PostgreSQL/JDBC 业务+账本目标（独立 DataSource/transaction manager，非 EDA 核心库的 fixture receipt 表）。参考 B1 Python 协议是小规模可验证行为示例，须完成正式 v2 跨语言协议和真实 app 协调器接线。对每种 sink 声明能力；缺可靠事务/幂等证明的 connector 不准启用强一致交付，降级行为必须显式另行设计。

### 4.3 迁移、安全、生命周期

暂停旧 worker，记录 schema version，在可回滚迁移策略与受控恢复中增加 target-specific run/lane/checkpoint/plan、projection/payload 与 unique constraints。只有能证明现有 lane/source/scope/target 和 pinned references 的旧记录可迁移到 `offline-fixture-v1`，歧义 quarantined，不默认补齐。所有 API entry/list/manual/drop/replay/abort/maintenance 与 queued/scheduled 执行重新检查源 scope target grant 及权限撤销；避免旧 auth/target 泄露。snapshot GC 保留所有 target checkpoints 与运行中的 reselection/replay/staged 引用，先验证没有 pin 才回收。旧 fixture 用显式默认关闭，不保留隐藏安全绕过。生产通信以可配置外部端点 allowlist、TLS 身份认证、SSRF 防护（包括 DNS 重绑定和私有地址控制）、无 redirect、严格 body/timeout/分页/队列上限、凭据引用及脱敏日志为前提；本地参考只允许数值 loopback，不配置公网上的业务写入。

### 4.4 B2-P0 纯 Java wire building block（本轮已实现）

`PlatformWireV2` 是正式 v2 核心协议逐步接线的第一个独立模块。它不访问目标服务、数据库或授权信息。稳定 route lane（含物理目标分区）；冻结 Plan 绑定源/目标注册和映射版本、源修订/快照摘要、上一成功目标 sequence/投影与新投影；canonical scalar projection (NULL/STRING/BOOLEAN/INTEGER/DECIMAL，MISSING省略，复杂类型显式不支持)，严格 UTF-8 length framing、字段按 unsigned UTF-8 排序、统一数值上限、可往返 decode、immutable bytes/digest。事件 binds typed key/op/old+actual after payload digest；相邻批次 phase/order/key uniqueness/aggregate payload caps；manifest 绑定 plan/sequence/batch；receipt 绑定终态、epoch、成功 sequence + committed projection，旧 exact terminal 可读不授权写。空增量不改变投影，初始空清单只接受明确 canonical empty projection marker。

纯协议不验证实际投影全状态、签名真实授权、target transaction；后续需实现复杂类型 wire、全投影规范化及 HTTP framing limits，测试真实 mapper/receiver 并与 Java 协调器接线。

### 4.5 B2-P1/P2/P3（新增 Java 构件与真实参考链路）

- P1 `PlatformPlanningV2`：服务端配置的参考注册绑定，物理 target partition 独占、精确源/scope/target 权限，发起人撤权后禁止目标写入，独立 RECONCILE 仅核对既存认证终态。完整不可变 bounded target projection，记录 source ordinal/revision/digest 和独立 target successful/consumed sequence；映射只产生对应稳定键的 canonical payload，旧映射投影保留、关系端点须完整。纯确认计算不等同持久化。P1 原始 in-process binding 仅可用原确切对象；P4 已新增历史版本恢复构件，真实 Pg 跨进程恢复仍未验证。
- P2 `ReferenceHttpTargetV2` + `platform_wire_target_v2.py`：实际 Java v2 planner、二进制 HTTP/1.0、IPv4 loopback 数值地址、严格原始 CRLF/头语法/EOF/帧长度/认证、绝对期限、无自动重试；两个隔离 SQLite 目标库（相同引擎）按独立 lane 执行。Python 独立验证完整 route/plan/manifest/event、规范 scalar bytes、旧投影 CAS、事务内完整业务落库 + FK + 新完整目标投影 digest + immutable receipt。实际验证 finish 提交后故障注入丢失回复、精确终态核对、fence、abort、mapping 版本升级、no-op、跨 lane/漂移拒绝及 DB reopen。
- P3 `PlatformStoredCodec` + `JdbcPlatformLedger` + `docs/migrations/V2-P1-DRAFT.sql`：实现有界规范持久化 manifest 与完整投影、冻结 batch/event 冗余行验证、完整变更集等价证明、注册 content-addressed 版本、PostgreSQL post-lock clock_timestamp + UTC 租约/fence、目标 checkpoint + terminal receipt + plan state 的单事务 CAS、未知提交精确重载与 lane 留存上限。必须使用显式验证 migration 和 marker，未启用自动 schema；JDBC 代码已编译，**未实际连接 PostgreSQL 或运行数据库事务**。H2 租约墙钟机制尚不支持。SQL 仅通过 SQLite 结构 sanity，真实 PostgreSQL dialect/多进程/事务测试仍是门槛。

### 4.6 B2-P4/P5（持久恢复构件与两条异构参考链路）

- P4 `PlatformResumeCoordinatorV2`：从 ledger 精确加载已冻结序号、历史 immutable component registry、来源/旧 checkpoint 投影/manifest 绑定，不重新读取源或映射；操作期间固定认证主体并重新获取 grants；先检查既存 terminal，再恢复同一 claim；未知 acquire/commit 精确重查，abort-only 仅消费序号而不发布业务。RECONCILE 对目标只读，禁止新业务写入。实际 Java 17 项控制流检查采用 in-process bindings 和替身 ledger/transport；真实 PostgreSQL historical restore 编译但未执行。schema marker 更新至 `v2-p4-reference`。`reference/run_pg_wire_acceptance.py` 是明确 opt-in 的真实 JDBC 验收，限定预先准备、完全空的 localhost eda_ref_* 数据库。**没有公共 accept 端点或持久幂等 request reservation，未接入现有 EDA Spring。**
- P5 `ReferenceObservationV2`：服务端固定 private immutable export 及固定鉴权数值 loopback HTTP source，独立 Python producer 验证 CSV manifest 或实际 SQLite 一笔只读事务，完整 typed projection 帧、固定 source/scope/version/ordinal/revision/digest、严格 bounded bytes；不把 source 文件路径属性检测视为 descriptor TOCTOU 防御，要求受信发布者不替换或原地改写已发布版本。
- P5 `ReferenceFileTargetV2`：独立于 SQLite 的本地文件目标机制，受信私有 POSIX 目录，预先存在且持久的父目录，稳定跨 JVM 文件锁 + JVM 锁，业务投影/序号/暂存/epoch/terminal evidence 单一有界 state；校验 canonical digest/完整不变量，先 fsync 临时文件、atomic rename、fsync 根及预先存在的父目录，再确认；未知结果精确 reopen 后强制持久化及查核；不能将普通实际故障注入宣称为物理掉电或 HA 证明。不支持共享文件系统、生产 HA 或无限 retention。
- **两条异构参考链路实测**：CSV→Java file source→Java planner→真实原子文件目标；SQLite→本地鉴权 HTTP source→Java planner→独立真实 SQLite HTTP 目标；四个 source revisions 的事件量 6/7/1/0，字段值、typed quantity、关系 note/目标删除和最终投影一致，目标关闭重开；文件目标独立测试实际两 JVM fencing、rename 前后故障、准确终态、abort/no-op、损坏拒绝。均非旧 fixture Spring app 的 endpoint 或 native DELTA 证据。

### 4.7 核心实现顺序（剩余应用内接线与真实环境验证）

1. 将独立 v2 ledger/migration 纳入真实 EDA 应用，完整验证 Postgres（另行验证 H2 clock），固化历史配置 registry、真实授权入口、GC pins；这必须在已授权完整构建环境进行；
2. source authority/coverage proof/native cursor materialization，启用历史注册绑定和应用内冻结 run 恢复；
3. 公共 API 先完成持久、scoped idempotency request reservation（在 source read 前），再冻结 plan/映射；将 v2 payload/transport 与持久化 ledger/coordinator 接线，真实数据库恢复/丢回复/lease/CAS 验证；
4. independent local REST source and JDBC/source adapter，独立 PostgreSQL/JDBC sink、HTTP sink；已实测参考的 file/SQLite 两种机制不能替代生产目标证据；仅普通合成库存或公开通用任务数据；
5. actual Java17 Maven test、独立 H2/Postgres + HTTP/SQL end-to-end、failure and scale tests；每轮独立复审 H/M 清零，不允许以静态审查替代执行证据。

## 5. 真实目标验收矩阵

| 测试门 | 本次证据 | 全平台完成条件 |
|---|---|---|
| P5-A source | CSV + SQLite HTTP 本地实际读取；严格校验测试 | 两源在 Java app 实际运行；真实 FULL 与完整快照差分；支持时 native DELTA 有真实覆盖/游标物化证据 |
| P5-A API | 可执行 harness、独立差分/哈希及跨 scope 校验代码 | Java Jar 启动，八次实际 run、精确有序变化/权限/快照链接 |
| P5-B1 ref target | SQLite 实际业务表、direct 和 HTTP、事务/原子回滚/重启/幂等/fence/terminal | 参考目标通过，不替代 B2 |
| P5-B2 core | P0–P5 独立通用 Java 构件，实际 CSV→file 与 SQLite→HTTP SQLite 两条参考链路；JDBC ledger/恢复编译、DDL 结构，应用未接线 | 真实应用的两个异构 target 引擎，协议 payload/映射版本变更/旧值 drift、多目标 lag、同目标 key collision、源游标 lineage 和 target baseline、进程恢复/跨 epoch/失败/abort、权限撤销、迁移/GC/性能和数据库事务均有实际证据 |
| 可选厂商连接器 | 不在总门 | 按业务需要单独设计和验证；不阻塞平台研发 |

## 6. 本轮明确不可宣称

- Python 参考测试不是 Java EDA 的全量 Maven/JUnit 或 EDA checkpoint 验收。
- B1 的两个传输不是两个目标引擎；post-success consumer 不是 EDA coordinator 内实际可靠交付。
- R3 drop 用完整快照差分，不等同权威 FULL 或真实 native DELTA。
- DOORS/AirEdge 的真实 SDK 不参与此阶段验收，不暗示已集成。
