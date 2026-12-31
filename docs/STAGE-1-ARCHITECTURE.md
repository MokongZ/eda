# EDA 第一阶段：平台产品架构重整规格说明

本文档对应 EDA 路线重排后的**第一阶段（平台产品架构重整）**，目标是在保留 V5 R3 与 Gate 13（P5–P13）高可靠底层交付能力的前提下，将工程重心从“底层交付协议”重整为“以页面可配置业务闭环为中心的低代码数据集成与跨系统业务关联平台”。

> 诚实边界说明：第一阶段完成的是**统一产品控制面、新旧执行体系融合、插件扩展契约、数据分层规范与正式前后端工程骨架**；数据源页面向导、真实 JDBC/REST 连接器、可视化字段映射/关联设计器与定时调度属于第二阶段及后续建设范围，当前仍保持生产默认关闭状态。

---

## 1. 产品定位与边界

### 1.1 最终定位

**EDA（Engineering Data Acquisition）** 定位为面向企业与工程研发领域的**低代码数据集成与跨系统业务关联平台**，围绕以下三个核心价值演进：

1. **接得快**：常规业务系统（数据库、REST API、文件、消息）通过页面配置即可完成接入，不因新增同类系统而修改核心代码。
2. **管得住**：推（Push）与拉（Pull）模式统一纳入版本化配置中心、权限体系、幂等执行、容量预算与审计血缘管控。
3. **用得好**：提供原始追溯、标准模型转换、跨系统业务实体关联与数据服务，让分散在 ERP / PLM / MES / 研发工具中的数据形成可查询、可追溯的业务网络。

### 1.2 边界约束

| 维度 | EDA 负责 | EDA 不负责 / 禁止行为 |
|---|---|---|
| 源系统交互 | 只读采集、被动接收推送、元数据发现 | **绝不回写或修改源业务系统** |
| 厂商绑定 | 通用多源异构协议与可扩展 SPI | 不以 DOORS / AirEdge 或商业 License 作为平台验收前置条件 |
| 低代码安全 | 受限声明式配置与白名单规则算子 | 禁止前端提交任意脚本/Java/SQL/未授权 URL 或凭据 |
| 底层可靠性 | 内部自动管理幂等键、租约、检查点与回执 | 常规业务流程隐藏 `Lane ID / Sequence / Epoch / Manifest` 等底层术语，仅在高级诊断视图暴露 |

---

## 2. 核心业务对象体系

EDA 后续所有阶段统一围绕以下核心业务对象建设，每个配置类对象均遵循**不可变版本（Revision）+ 草稿/发布/停用生命周期 + 审计留痕**模型：

| 核心对象 | 职责 | 当前落地状态（Stage 1） | 规划阶段 |
|---|---|---|---|
| `ExecutionPort` | 统一执行扩展接口（隔离底层引擎实现） | **已落地**（`drop`、`platform-v2`） | Stage 1 |
| `Pipeline` / `Revision` | 统一控制面管道定义及不可变配置版本 | **已落地**（`PipelineCenter` + `eda_pipeline*`） | Stage 1 |
| `PipelineRun` | 统一控制面幂等运行实例与引擎状态映射 | **已落地**（`eda_pipeline_run`） | Stage 1 |
| `ConnectorType` | 连接器能力声明（源/目标、FULL/DELTA、元数据、事务） | 仅预置参考 Profile 类型（`ConnectorProfiles`） | Stage 2 |
| `DataSource` / `Target` | 页面可配置的数据源/目标实例与独立凭据引用 | 服务端静态配置 + P7-A 受控路由注册 | Stage 2 |
| `Dataset` | 数据源下的表、接口资源、文件集等采集对象 | Metadata 只读观测骨架（P8-A） | Stage 2 |
| `DataModel` / `FieldDefinition` | 标准业务模型及强类型字段、主键与关系定义 | 纯模型校验构件（`BusinessMetadataV1` / `MappingDraftV1`） | Stage 2 |
| `MappingRule` | 声明式入站/出站字段映射与白名单转换规则 | P9-B JSON 草案预览发布（后端+旧控制台） | Stage 2（图形化） |
| `AssociationRule` | 跨系统业务实体关联规则与匹配策略 | 纯算法模块（`BusinessAssociation`） | Stage 2 |
| `QualityRule` | 数据质量规则（警告/硬门控）与异常隔离策略 | 纯算法模块（`BusinessQualityV1`） | Stage 4 |
| `Schedule` / `TaskOccurrence` | 定时调度、Push 触发与稳定发生实例去重 | 纯发生标识构件（`BusinessTaskOccurrence`） | Stage 2–3 |
| `DataLineage` | 运行、版本、摘要与目标回执全链血缘 | 本地账本执行级血缘查询（P13-B） | Stage 4（字段级） |
| `DataService` / `Subscription` | 关联业务视图查询 API 与下游订阅分发 | 规划中 | Stage 2 / 4 |

---

## 3. 统一配置中心设计

统一配置中心由 `com.eda.control.PipelineCenter` 与 `com.eda.control.ControlController`（路径 `/api/control/**`，默认随 `eda.control.enabled` / `eda.fixture-mode` / `eda.platform-v2` 显式开关启用）提供，PostgreSQL 独立迁移见 [V2-STAGE1-CONTROL-DRAFT.sql](file:///Users/jojo/Desktop/code/project/eda/docs/migrations/V2-STAGE1-CONTROL-DRAFT.sql)（H2 开发模式同步在 [schema.sql](file:///Users/jojo/Desktop/code/project/eda/src/main/resources/db/schema.sql) 维护）：

- `eda_pipeline`：管道逻辑标识、绑定的逻辑路由 `(engine, source_id, scope_key, access_mode, target_id)`、最新版本号 `revision`、当前生效版本号 `active_revision`（可空），单路由硬上限 50 条、列表查询硬上限 200 条。
- `eda_pipeline_revision`：追加式不可变版本记录 `(pipeline_id, revision)`，保存 `title`、`description`、`binding_version`（底层引擎配置指纹）、`action`（`DRAFT` / `PUBLISHED` / `DISABLED`）、`actor`、`created_at`。
- `eda_pipeline_run`：统一运行触发记录，复合主键 `(pipeline_id, id)` 隔离不同管道的请求 UUID，绑定 `(pipeline_id, revision)`、`actor` 及底层引擎返回的 `native_id` 与可选 `sequence_no`；传递给底层引擎的幂等键按 `(pipeline_id, requestId)` 域隔离摘要生成，避免同路由多管道键冲突。

### 3.1 版本状态机与并发控制

```text
  create (expected=0)       publish (expected=N)         disable (expected=M)
  ─────────────────▶ DRAFT ───────────────────▶ PUBLISHED ──────────────────▶ DISABLED
                      ▲  │                         │   │
                      │  └── edit (expected=N) ────┘   │ edit (expected=M)
                      │        (保留原 active)          ▼
                      └────────────────────────────── DRAFT (新草稿 vM+1, active 仍为 vM)
```

关键不变量：
1. **乐观并发（CAS）**：所有写操作（编辑、发布、停用）必须携带 `expected` 版本号，通过 `UPDATE eda_pipeline ... WHERE id=? AND revision=?` 原子校验，并发冲突返回 `409 Conflict`。
2. **编辑不中断运行**：对已发布管道保存新草稿只推进 `revision`，保持 `active_revision` 不变；直到显式发布新草稿后才切换生效版本。
3. **底层绑定漂移防线**：创建草稿时记录 `ExecutionPort.resolve()` 返回的底层绑定指纹（`platform-v2` 为 `(laneId, sourceVersion, targetVersion, mappingVersion)` 的 SHA-256 摘要）；发布和启动运行时调用 `ExecutionPort.verify()` 复核，若底层配置/映射已变更则返回 `409 Conflict`，阻止静默使用错配绑定。
4. **准入加锁、外部 I/O 无锁与统一恢复闭环**：`start()` 在数据库事务内以 `SELECT active_revision FROM eda_pipeline WHERE id=? FOR UPDATE` 串行化运行准入与发布/停用竞态，落库 `eda_pipeline_run` 后立即释放事务锁，再以确定性域隔离幂等键调用底层引擎。若预检发生底层绑定漂移 `409` 则自动清理未落地占位行；若运行停留在 `UNCONFIRMED / RESERVED / FROZEN`，可通过原请求重入或 `POST /api/control/pipelines/{id}/runs/{requestId}/recover?action=RESUME|RECONCILE|CANCEL|ABORT` 推进、核对、取消或安全中止，避免通道永久卡死。

---

## 4. 数据分层与存储策略

为改变“只做传输交付、缺少数据管理层”的偏差，EDA 采用**三层逻辑数据架构**，按业务需要决定持久化粒度，避免无意义的三份全量物理拷贝：

| 逻辑数据层 | 职责 | 底层复用构件与存储承载 |
|---|---|---|
| **原始数据层（ODS）** | 保存外部系统不可变原始观测，用于审计追溯、解析修复与历史重跑 | 离线快照 `LocalSnapshotStore`（内容寻址 `snap-<sha256>`）；v2 `eda_v2_projection` 源观测帧与来源摘要 |
| **标准模型层（Canonical）** | 消除异构源字段、类型、空值/缺失语义差异，提供统一强类型实体与关系 | `CanonicalTypedValue`、`PlatformWireV2.Projection`（独立 `RESOURCE`/`RELATION`）、`LowCodeMappingV1` 与 `eda_v2_mapping_definition` |
| **业务关联层（Business）** | 按业务规则组织跨系统实体关系网络，支撑追溯矩阵、影响分析与查询 API | 复用 `BusinessAssociation` 纯关联引擎；Stage 2 新增受控持久化关联表、多源观测向量与业务查询接口 |

### 4.1 账本与容量治理策略

- **控制面与数据面分离**：`eda_pipeline*` 仅保存轻量配置、版本元数据与运行索引；业务载荷、差异暂存、目标检查点与回执继续由对应执行引擎独立持久化。
- **通道容量与逻辑分层归档**：`platform-v2` 沿用 Gate 13 的 `eda.platform-v2.retention` 活跃区限额与同库逻辑归档配额，通过 `GET /api/platform/v2/capacity` 提供 80% 预警并在控制台诊断页可视化展示；达到硬上限时事务回滚冻结，禁止静默丢弃幂等键或回执。
- **后续演进**：物理冷热数据搬迁、多进程分布式 GC Pin 协调在 Stage 3–5 结合持续调度落盘验证。

---

## 5. 新旧执行体系统一融合架构

历史代码并存两套执行体系：V5 R3 离线交付链路（`ExtractionService` + `LocalDropConnector`）与 P5–P13 通用可靠账本链路（`PlatformRunServiceV2` + `ManagedPlatformRegistry` + `JdbcPlatformLedger`）。Stage 1 通过**控制面统一、数据面隔离**策略完成收口：

```text
                    Vue 3 统一控制台 (/console/index.html)
                                   │
                                   ▼
                 ControlController (/api/control/**)
                                   │
                           PipelineCenter
              (统一授权校验 / 版本管理 / 幂等准入 / 状态聚合)
                                   │
                     ExecutionPort SPI (按 engine 路由)
                     ┌─────────────┴─────────────┐
                     ▼                           ▼
         DropExecution ("drop")      ManagedExecution ("platform-v2")
    [eda.fixture-mode=true 启用]    [eda.platform-v2.enabled & managed-registry]
                     │                           │
                     ▼                           ▼
        ExtractionService (R3)         PlatformRunServiceV2 (V2)
        offline-fixture-v1 离线检查点   PostgreSQL 事务账本 / 目标独立检查点
```

隔离保障：
1. 两个实现通过 Spring `@ConditionalOnProperty` 按需装配，默认全部关闭（Fail-Closed）。
2. 两套引擎的检查点、变更暂存和目标回执**完全独立**，`DropExecution` 只能操作 `offline-fixture-v1`，`ManagedExecution` 禁止使用 `offline-fixture-v1`。
3. 所有上层页面与后续调度器只需面向 `ControlController` / `PipelineCenter`，不再直接耦合两套不同语义的任务入口。

---

## 6. 插件扩展规范（SPI 契约）

### 6.1 Stage 1 已落地的执行扩展接口：`ExecutionPort`

位于 [ExecutionPort.java](file:///Users/jojo/Desktop/code/project/eda/src/main/java/com/eda/control/ExecutionPort.java)：

| 方法 | 契约要求 |
|---|---|
| `id()` | 返回稳定唯一的规范化引擎标识（如 `drop`、`platform-v2`），用于路由绑定与 Spring 容器注册 |
| `choices(Token actor)` | 仅返回当前主体已获授权的逻辑路由候选，不得泄露未授权源/目标存在性 |
| `resolve(Token actor, Route route)` | 校验主体授权与路由有效性，返回确定性配置绑定指纹；无效或越权必须拒绝 |
| `verify(Token actor, Route route, String version)` | 默认复核当前绑定指纹是否与历史发布版本一致，漂移即抛出 `409 Conflict` |
| `start(Token actor, Route route, String version, String key)` | 复核绑定与授权后以幂等键 `key` 触发执行，返回引擎原生标识、序号与当前状态 |
| `inspect(Token actor, Route route, String nativeId, Long sequence)` | 复核授权后查询该运行的最新权威状态 |
| `inspectAll(Token actor, Route route, List<RunRef> refs)` | 批量查询多条运行状态（`ManagedExecution` 单次构建路由目录，消除 N+1 扫描） |
| `recover(Token actor, Route route, String key, String nativeId, Long sequence, RecoveryAction action)` | 受控恢复接口，支持 `RESUME / RECONCILE / CANCEL / ABORT` 与历史版本序号执行 |

### 6.2 扩展安全红线（适用于 Stage 1 及 Stage 2+ 全部插件）

1. **可信装配**：插件通过受信任 Spring Bean / 显式白名单注册，禁止动态加载未签名脚本或在页面执行任意表达式/Java 代码。
2. **逻辑标识隔离**：控制面配置与前端 API 仅传递逻辑 ID（`source`、`scope`、`target`、`mode`），物理连接地址、凭据引用、SQL 与路径策略由服务端独立管理。
3. **默认拒绝与每次复核**：任何读取、预览、发布、启动或查询状态操作均须先经 `ApiAuthenticationFilter` 认证，并在插件内重新校验角色与范围授权。
4. **Stage 2+ 规划扩展点**：后续将沿同一安全边界演进 `ConnectorPlugin`（JDBC / REST / File / MQ）、`SchemaDiscoverer`（只读有界元数据发现）、`TransformOperator`（声明式白名单转换算子）和 `AssociationMatcher`（跨系统实体关联算子）。

---

## 7. 正式前后端分离工程与安全规范

### 7.1 前端工程结构

正式管理控制台位于 `frontend/`，采用 **Vue 3 + TypeScript + Vite + Lucide + Playwright**：

- 源码入口：`frontend/src/main.ts`、`frontend/src/App.vue`
- 类型与受控客户端：`frontend/src/types.ts`、`frontend/src/api/client.ts`
- 页面与业务组件：`LoginPanel.vue`、`PipelineModal.vue`、`PipelineDetail.vue`、`RoutesView.vue`、`RoadmapView.vue`
- 样式系统：`frontend/src/styles.css`（纯 CSS 类，零内联样式，无外部字体/图片依赖）
- 端到端浏览器测试：`frontend/tests/console.spec.ts`

### 7.2 打包与静态壳安全契约

1. **精确三文件输出**：`frontend/vite.config.ts` 固定 `base: '/console/'`、`cssCodeSplit: false`、`inlineDynamicImports: true`，构建产物严格限定为 `frontend/dist/index.html`、`frontend/dist/app.js`、`frontend/dist/app.css`。
2. **Maven 集成**：`pom.xml` 将 `frontend/dist` 作为资源打包到 `static/console`，随 Spring Boot 服务在 `/console/index.html` 提供访问。
3. **严格 CSP 与受控默认关闭静态壳**：`ApiAuthenticationFilter` 仅在启用对应模式（`eda.control.enabled` / `eda.fixture-mode` / `eda.platform-v2`）时对 `GET /console/{index.html,app.js,app.css}`（以及启用受管注册表时的旧版 `/platform-ui.{html,js,css}`）免认证放行；全部开关默认关闭时静默拒绝，不暴露任何控制台资源。放行时强制下发：
   - `Content-Security-Policy: default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'`
   - `Cache-Control: no-store`、`X-Content-Type-Options: nosniff`、`Referrer-Policy: no-referrer`
4. **纯内存会话与在途请求中止**：令牌仅驻留于 JS 内存变量，禁止写入 `localStorage`、`sessionStorage`、`document.cookie` 或 URL；所有 `fetch` 强制 `credentials: 'omit'`、`redirect: 'error'`、`cache: 'no-store'`；退出会话时立即通过 `AbortController.abort()` 取消在途请求并清空内存状态。
5. **旧版诊断台定位**：`/platform-ui.html` 保留为内部低阶诊断工具，供运维排查底层注册表、映射草案与恢复操作；业务用户统一使用 `/console/index.html`。

### 7.3 本地开发与构建命令

```bash
# 1. 前端类型检查与生产构建（生成 frontend/dist/{index.html,app.js,app.css}）
npm --prefix frontend run build

# 2. 前端 Playwright 浏览器测试（含严格 CSP 与无持久化存储验证）
npm --prefix frontend test

# 3. 后端 Maven 编译、打包与常规测试（自动纳入 frontend/dist -> static/console）
mvn clean test
```

---

## 8. 第一阶段验收清单与第二阶段衔接

### 第一阶段完成项

- [x] 产品边界、核心业务对象与三层逻辑数据架构定型（本文档）
- [x] 统一配置中心 `PipelineCenter` + `ControlController` + `eda_pipeline*` 三表持久化与版本状态机
- [x] 新旧执行体系通过 `ExecutionPort`（`DropExecution` + `ManagedExecution`）统一收口且检查点严格隔离
- [x] Vue 3 + TypeScript 正式控制台工程落地，通过严格 CSP 下 Playwright 真实浏览器测试
- [x] H2 集成测试与 PostgreSQL 17 端到端回归（含 Gate 13 全量测试及控制面 `ManagedExecution` + `/console/*` 验收）

### 第二阶段入口（首个业务可用 MVP）

进入第二阶段时，以**“无需修改业务代码，在页面完成 ERP（PostgreSQL）+ PLM（REST API）数据接入→元数据发现→模型建模→可视化字段映射→跨系统关联→定时调度→关联数据查询 API”**为唯一验收标准，所有新增配置均注册至统一控制面与版本化存储中。
