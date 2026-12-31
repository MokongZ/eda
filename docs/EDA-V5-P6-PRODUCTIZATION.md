# EDA 通用平台产品化 P6–P13 设计基线 / P6 R1 交付说明

现有 GitHub 基线：`6b1df8f5b3d8c767825c7dcd638e5a09b3ebeaae`，P5交付37文件及完整153文件逐 blob SHA 核对一致。此前用户本地 Java17 Maven 69 个测试通过；此次云环境并无 Java17 或完整 Maven 依赖，未能够复现用户的 Maven 环境。

目标：不是新增更多协议样例，而是让普通业务系统通过页面配置即可完成数据采集、元数据发现、字段映射、业务关联、调度和可靠交付。禁止将当前参考工具、静态设计或模拟数据等同已上线产品。ERP/PLM/MES均用普通办公库存、供应商、订单等合成数据。DOORS/AirEdge不是平台验收前置条件。

## 1. P6 新旧执行框架集成：先打通可靠任务入口

R3旧入口保留且仍默认禁用真实执行；仅属于 `offline-fixture-v1`，不得共享v2 checkpoint。P6 采用同一 Spring 进程中的受控 v2 请求服务，不把旧 ChangeResp 或事后消费者冒充核心交付。所有新业务操作向 v2 演进，逐步将通用 task list / scheduler / UI 接入此入口。此轮不迁移遗留运行记录，也没有完成旧 UI/API 的统一投影或自动任务迁移。

- P6新数据库迁移 `V2-P6-DRAFT.sql` 显式在已经验证的P4 PostgreSQL schema之后执行。升级前**必须停止所有旧 P5/P6 worker，完成/取消P5所有待终结 v2计划**。迁移按事务锁住checkpoint/plan；marker CHECK失败即必须回滚整个事务。应用启动拒绝缺失marker、H2、未链接的非终态旧计划。P6之后禁止用旧 P5 二进制或写入方继续操作该DB；旧二进制不能识别P6。版本迁移仍草案，不自动执行，不部署生产，不猜测遗留计划。
- `eda_v2_request`：`(lane_id, initiating_principal, SHA256-domain-framed Idempotency-Key)` 唯一；候选序号单活，CANCELLED墓碑不消耗checkpoint、原key不能复活。保留所有状态，每lane上限1000；不得自动删除导致幂等键复用。预防跨配置/跨账号/跨目标串单。
- 服务先对可信当前Catalog验证PLAN与EXECUTE，再事务预约（同lane checkpoint锁），释放DB事务后读完整参考源、映射，冻结前再次确认原主体与同一版本授权。相同key的并发只允许一个成功freeze；冻结前可能发生多个只读源观测，尚未固定源时按首次成功冻结为准；冻结成功后不再次读源或映射。冻结计划与预约状态同在一笔transaction。未知提交精确按原key/原runId查找并核验manifest与版本，未确认时只可同key重试或取消预约。
- 未冻结预约可由授权operator列出当前lane的唯一待预约，依据精确runId+sequence取消。取消与冻结持有同一checkpoint锁，迟到planner不能冻结已取消/被替换的slot。冻结后只能走现有v2 target-aware execute/abort/reconcile。源确认为FULL快照差分；非 native DELTA。
- 执行仍用P5已存在的不可变 plan/payload、独立目标checkpoint、exact historical binding、认证终态回执、fencing与恢复。请求不直接携带URL/SQL、凭据、payload或权限；scope/target权限先于任何查询。
- P6采用部署进程已存在的**可信、静态、不可变配置授权**；没有热加载、动态撤权、动态配置版本变更。变更需停机及重新加载可信Catalog；P7引入实时授权/版本解析与发布状态后，才能宣称动态撤权与UI发布。
- 默认 `eda.platform-v2.enabled=false`；显式启用必须 PostgreSQL、完整已验证schema及可信 `Catalog` bean、至少一个已注册DB route；不允许 `allow-test-fixture=true` 或将 `offline-fixture-v1` 用作v2目标。P6本轮不提供生产默认 catalog/凭据；仅受控测试通过程序化装配。

### API 与状态

| HTTP | 入参 | 权限 |
|---|---|---|
| POST /api/platform/v2/requests | source,scope,mode,target查询参数；Idempotency-Key header | INGESTOR+OPERATOR |
| GET /api/platform/v2/requests/by-key | 同上（无读源） | 原主体 INGESTOR+OPERATOR |
| GET /api/platform/v2/requests/pending-reservation | 同一路由查询参数 | OPERATOR |
| GET /api/platform/v2/requests/{runId} | 路由+sequence | OBSERVER |
| POST .../{runId}/cancel-reservation | 路由+sequence | OPERATOR |
| POST .../{runId}/resume | 路由+sequence+operation=EXECUTE/ABORT/RECONCILE | OPERATOR；EXECUTE还需原主体INGESTOR |

状态 RESERVED / CANCELLED / FROZEN / TERMINAL，TERMINAL必须含 FINISHED 或 ABORTED 及 receiptId。状态投影故意不泄露完整业务数据、原始秘密或idempotency key。P6先安全支持手动触发；后台调度、跨系统关联、UI与动态注册须P7–13实现。

## 2. P7–P13 总体产品设计（后续实现与逐轮独立复审）

约束：不平行再造另一引擎，不新增不同语义的任务状态。每轮独立设计/代码review至High、Medium清零，保持原API向后兼容；新增接口默认拒绝，按scope授权。不能把功能开关、静态UI或未运行harness当成功。

| 阶段 | 数据模型 / API / UI | 真实验收条件 |
|---|---|---|
| P7 连接器配置 | `connector_type`能力声明（源/目标/支持FULL/DELTA/metadata/transaction）；稳定 logical ID/physical partition；`connector_config_version` 不可变canonical digest, active pointer CAS；secret reference独立。管理API draft→check→publish/retire；通过已登记的endpoint/credential policy选择配置而非运行任意代码、raw SQL。前端从此同步开工：连接器卡片、连接测试及审批状态。 | 在页面添加第二个同类型普通系统，连接测试只读有界；发布新配置时旧frozen run使用留存版本，潜在物理目标漂移拒绝；跨授权查/改拒绝，secret从不返回，恶意SSRF/路径/sql拒绝；进程重启动态配置保留。 |
| P8 元数据 / 模型 | 源端 `discover/preview` 能力按已登记scope、实体集、只读权限操作；属性schema标明typed scalar、nullability、identity、relation endpoints、单位及时区；预览上限、分页、遮蔽敏感字段、质量提示。版本化business model及source schema基线；schema drift需显式确认、旧版plan保留。 | ERP商品/供应商表、PLM目录REST、MES出入库CSV各读取真实元数据和限制行数的合成样例，字段缺失与类型漂移可见。 |
| P9 字段映射 | 结构化声明式规则AST白名单：rename/select、类型转换、trim、literal/default、字典映射、数值精度、时间规范化、coalesce等；显式MISSING/NULL，禁止任意表达式执行或脚本。draft→sample preview→validate→publish immutable version，发布时检查ID/关系兼容，不更改旧投影。 | 配置不同字段名称和数量类型，不改代码即可生成统一Item/Supplier/StockMovement；非法转换、重复identity、超出配额原子拒绝或显式隔离，映射升级重算新投影而不重释旧target state。 |
| P10 普通业务关联 | `association_rule_version` 配置source entity、匹配键、目标schema、1:1/1:N、未匹配/多匹配策略与source provenance。跨源必须固定每个源观测revision/digest及完整覆盖；多源组合模型作为独立受控source partition, 只在全部边界完整时派生关系；孤儿/歧义不推断删除。跨业务系统禁止隐式合并或不明覆盖。 | 合成商品sku、supplierId、orderNo做明确关联；同名不同键、重复候选、缺少一边源/删除、更新及仅关系变更可复现。目标关系端点一致，映射版本和关联版本pin到同一run。 |
| P11 Push/Pull 与调度 | 一个task定义版本绑定route/model/mapping/association。Pull调度和Push ingestion统一通过请求预约→immutable source observation→freeze→delivery；持久队列、任务级幂等作用域、scheduler lease/CAS、超时/重试/backpressure，service principal独立且每次验证权限。Push验证producer身份/完整声明/限额/重复和乱序，不能凭来件越权。源cursor与目标checkpoint分别更新。 | 手动、定时、push获得可追踪一致run，重复调度/重复push不二次业务写入，worker重启不丢；撤权后禁止新远端写入；DELTA只允许有权威覆盖、tombstone、父版本及原子物化证明的连接器。 |
| P12 可视化控制台 | 原有R3历史run只读、v2 task/route CRUD统一入口；源&目标列表、模型schema、字段mapping/association表单与预览、任务调度、run进度/receipt、失败/retry/cancel、版本差异、审计链接。前端无硬编码演示数据，调用真实授权API；cookie/CSRF或短期会话认证另行设计，不在浏览器持久化长期bearer；明确错误/不可用原因。 | 使用真实浏览器端到端完成新系统配置、preview、publish、调度、交付并查看真实target状态/收据，不需修改源代码。UI显示授权/失败/变更真实状态。 |
| P13 数据质量/血缘/运维 | 运行/源/观测/映射/关联/事件/目标receipt全链关联，质量规则按版本、warning vs hard gating；审计记录actor/time/version/action（不含secret/user data），保留策略与GC pins保护运行及历史checkpoint；metrics/P95、配额、告警、备份恢复、幂等保留、独立运维权限。 | 失败演练、权限审计、known bad 数据、数据血缘查询、取消/重试/丢响应恢复、存储容量/并发测试，确认目标业务/检查点始终一致。 |

### 2.1 跨阶段前置契约（独立复审后修订）

- **P7 前端与动态授权必须一起上线。** 浏览器使用受控短期服务端会话，安全 cookie + CSRF/Origin 校验，或经过完整威胁建模的等价机制；不把长期bearer放本地存储，不返回secret原文。每个读/写、preview、publish及后台执行都从可信动态授权服务解析主体、当前grant与撤权generation。配置解析与credential reference必须进程间一致；发布采用乐观CAS并保留历史binding，禁止已冻结run换物理目标。撤权Generation必须在每一远端操作发起前核对，禁止发起新的写入；已经在途的远端调用不能承诺撤回，只允许按exact receipt核对，不能改变计划。连接测试只对注册白名单协议、数值/IP/CIDR、域名和TLS身份发起，解析/连接时重新检查实际IP，禁止redirect、代理绕行、DNS重绑定或对未知内网/元数据地址发起请求。
- **P10 跨源一致性。** 每个派生模型定义required source集合及允许的水位窗口，优先权威共同epoch；无法提供共同epoch的普通源只能显式标记“异步观测向量”，记录每个源的revision、ordinal、digest、scope coverage proof与采集时间，验证bounded freshness/skew及每源单调不回退。源缺失、失败、过期、部分读取、乱序、覆盖权限漂移时冻结失败或只提供不写入的预览；不得根据不完整数据推断更新/删除。即使异步向量都处于时间窗口，也可能有因果顺序漂移；异步关联模型必须明确一致性等级，破坏性删除只能由权威tombstone或共同epoch证明，或经业务确认并配置的多次连续完整有效向量稳定观察窗佐证（窗口与候选证据持久、重启可恢复，每源序号严格前进，权限/覆盖变化重置确认）；否则保留先前关系或将候选删除隔离待人工审核。单次异步观测绝不可仅因缺少匹配项自动删除。事务内持久化完整source vector、覆盖证明、规则版本和派生projection lineage；后续仅从已验证不可变向量计算，重复/迟到向量不能推进head或回退目标，目标仍按自己的成功投影差分。
- **P11 先解决持续调度容量和幂等生命周期。** P6有限参考1000预约/单lane不是可长时间运行的生产容量。P11调度前设计并验证归档区与活跃区，完整终态明细及幂等tombstone按明确保留策略持久化；保留可追溯的摘要/索引和唯一键，过期key不自动复活，禁止静默丢弃。历史配置、源物化快照、映射与关联版本、冻结payload、目标checkpoint、未确认terminal全部进入GC pin集合。达到硬配额时施加背压、暂停任务、明确运维告警并要求按策略恢复容量，不以无界增长掩盖问题。P13只扩展运维与审计展示，不延后这一正确性前置门。
- **P11 原生DELTA与调度去重。** 来源head游标、覆盖/tombstone证据、验证后完整物化快照引用、source ordinal/CAS和source vector lineage在同一durable事务推进；缺失或未知提交则精确核对，不读取新游标代替旧结果。每个目标基线与source head独立，目标失败不阻止已证实来源物化，也不得推进该target checkpoint。task version、触发类型、调度时间/时区、稳定的scheduled occurrence ID或认证producer message ID在源读取前持久预约；重启/补跑/重试使用同一键，重复或乱序不会另开业务操作。Push输入的producer版本、scope完整性和权限需独立验证；任何不支持权威native DELTA的源仅允许完整快照差分。

### 3. 最终真实业务验收矩阵

- 模拟ERP的真实 MySQL 普通供应商/商品表，PLM模拟 REST 产品目录版本，MES模拟 CSV出入库/数量；同一合成业务、不含敏感数据；按各 connector能力声明 source-native FULL or DELTA，不用完整快照差分冒充DELTA。
- 页面从零创建并发布数据源、目标、模型/映射及关联，触发至少一次 FULL，后续字段更新、关系变化、删除、空增量、新版本映射、并发、宕机/重启、丢回应、目标A失败但不污染B，真实 PostgreSQL事务目标和REST业务接收器开关；核对实际业务表/receipt/checkpoint，非仅HTTP 200。
- 用户开启另一 MySQL/REST/CSV系统，常规场景仅配置即可交付。未能证明上述门，不标P7–13完成或总体产品验收通过。

## 4. 验证和本地运行步骤

云端已核对精确base；`mvn -o test` 依赖解析阶段失败，缺 Spring Boot 3.3.0、JUnit、Jackson、MyBatis 等 jar；没有Java17，只有JRE21 jdk.compiler module。现有用户报本地编译没问题，不能把云端依赖失败当源码错误。此次对独立Java核心/参考模块按 `-source 17 -target 17` 编译，**不是**完整Java17/Maven编译；新增Spring配置/Controller/JUnit test未在本环境编译/运行。

云端实测49 Python tests（含新增5个SQLite DDL结构sanity）、236 Java reference检查、12跨语言 vectors、两异构参考链路通过。P6 guard Pg harness已编译未执行；HTTP harness未编译/执行。设计和静态代码review的High/Medium问题已修复，不能替代真实DB与HTTP测试。

本地正常 Java17/Maven 环境先核对版本并执行：

```sh
java -version
mvn -version
mvn clean test
mvn package
python3 -m unittest discover -s reference -v
classes="$(mktemp -d)"
javac --release 17 -d "$classes" \
 src/main/java/com/eda/domain/enums/AccessMode.java \
 src/main/java/com/eda/domain/model/CanonicalTypedValue.java \
 src/main/java/com/eda/delivery/protocol/ReceiverProtocol.java \
 src/main/java/com/eda/delivery/protocol/PlatformWireV2.java \
 src/main/java/com/eda/platform/*.java reference/Platform*.java
java -cp "$classes" PlatformWireSmoke
python3 reference/run_two_path_conformance.py --classes "$classes"
```

在已授权、**完全空且可废弃**、数值localhost的两个不同 PostgreSQL 测试数据库执行下一组测试（每个DB仅使用一次，保留schema和合成结果；不要使用原始业务DB或真实凭据）。通过本机环境变量设置：

```sh
# DB1: jdbc:postgresql://127.0.0.1:<port>/eda_ref_p6_request_<unique>
# export EDA_REF_PG_URL=... EDA_REF_PG_USER=... EDA_REF_PG_PASSWORD=...
python3 reference/run_p6_pg_acceptance.py --classes "$classes" --driver /local/path/to/postgresql-driver.jar

# DB2: 换成另一个空库 jdbc:postgresql://127.0.0.1:<port>/eda_ref_p6_http_<unique>
# 更新上述环境变量，不在命令日志输出密码
EDA_P6_HTTP_ACCEPTANCE=true mvn -Dtest=PlatformP6HttpAcceptanceTest test
```

DB1实际Pg服务+本地SQLite目标、失败恢复/幂等/取消/权限；DB2实际Spring HTTP服务+PG持久化+独立文件目标。DB2以临时目录、随机localhost端口、实际鉴权token运行；禁用测试鉴权绕过。通过HTTP测试后，才可将P6标记为应用级验收。若环境不符，提供原始Maven/PG报错，不要盲目移除测试或降低安全约束。
