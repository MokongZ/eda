# P13-A 质量、血缘及审计证据构件（纯 Java 参考实现）

## 范围与接线点

本阶段提供 P13 的真实可执行纯计算构件，基于已审批 P8/P9 模型及映射、已有 P5 `Catalog.plan` 生成的 immutable in-memory candidate。只对普通办公库存合成数据验证。不实现真实数据库审计事务、动态权限、质量规则 CRUD/界面、持续 metrics/SLO、实际备份恢复或 GC；不访问真实外部系统，不把纯校验当作真实来源/目标认证。P6 PostgreSQL/Java17 Maven/Spring 应用级验证仍是明确门槛。

**正确调用顺序：** 可信服务按当前授权取得已固定完整来源观测及对应的历史 model/mapping/quality policy，生成 exact FrozenRun candidate，执行 `BusinessQualityV1.evaluate(trustedExpectedPolicyDigest,policy,mapping,obs,run)`，在数据库 freeze 和远端交付之前检查 `report.requireHardGate()`。质量硬规则失败则拒绝整个计划，不能跳过不合格行后推断删除，不能偷偷修改源投影/映射；WARN 可按受控规则策略继续，但需把 exact 检查结果持久化。expectedPolicyDigest 必须来自可信配置/已批准且持久绑定的请求，而不是运行者自行挑选的 policy 摘要；本模块检查显式 mismatch 但并不证明该摘要被真实授权或已持久 pin。真正实现必须在同一可靠事务绑定 qualityReport、immutable config versions、reservation→freeze，并在执行/恢复时验证，而不能只在 UI 检查。当前模块没有修改 coordinator/数据库，**未自动阻断实际业务写入**。

## 质量规则

`BusinessQualityV1.Policy(sourceModel,targetModel,rules)` 内容寻址；唯一规则 ID、stage（SOURCE 或 TARGET）、准确 key shape、字段、kind、severity（HARD / WARN）、缺失和 NULL 策略分别 FAIL 或 SKIP、数值边界。每次发布保留完整 immutable policy 和 model 的 canonical config，摘要重算；不能信任客户端提供的摘要作为版本授权。

| Kind | 语义 |
| --- | --- |
| PRESENT | 缺失失败，存在 NULL 单独统计但不失败 |
| NON_NULL | 缺失和显式 NULL 均失败 |
| NON_BLANK | STRING，固定 Unicode White_Space 集合（含 VT、NBSP、U+3000，明确不包含 ZWSP、BOM）或空字符串失败；缺失/NULL按策略 |
| NUMERIC_RANGE | INTEGER / DECIMAL 精确 `BigDecimal` inclusive min/max，不浮点或隐式舍入；缺失/NULL按策略 |
| UNIQUE | 精确 typed value 在同一指定 stage/shape 内唯一；相同 canonical typed digest 的全部重复成员各计一次；缺失/NULL按策略 |
| ROW_COUNT | shape级行数 inclusive min/max，0–10,000。即使 shape 完全不存在也执行规则；失败计一个 aggregate rule violation，不生成虚假行 sample。 |

字段规则对零匹配记录的结果仍为零匹配、零违规；它**不是完整性证明**。需要最低数据量的业务必须显式配置 ROW_COUNT。NONE/空政策是“未配置质量规则”，不表示所有质量要求均已验证。未声明字段、类型、shape 等违反 P8/P9 模型会直接使 dry-run 失败，不以 warning 代替。关系身份与端点不改变。

`evaluate` 核验 sourceId/scope/registrationVersion/ordinal/revision/sourceProjectionDigest、exact candidate plan / manifest / mapper version，policy 的两个 model digest 与 P9 mapping 绑定；从准确的 pinned source projection 再执行映射，确认与 planned output projection digest 一致，然后在完整源及目标 projection 扫描所配置规则。它不会访问来源或目标端口。单个报告绑定 source/target logical IDs、lane、source/target registration versions、两个 model digest、mapping、quality policy、source revision/ordinal、source/prior target/next target projection digest、plan/manifest/sequence、actor correlation digest。报告及每条结果是不可变、按 ruleId 确定性顺序及内容摘要。

输出为规则匹配数、missing/explicit NULL/skipped/violations、有限的 opaque row correlation digest samples；不输出原始字段值、原始 key 或原始主体 ID。哈希仍为可关联信息，不是匿名化，应用需按真实权限隔离结果。Hard/Warn 统计是规则违规发生数，不是去重受影响记录数。

资源约束：128 rules、每 stage/shape 最多16 rules、每 rule 最多8个 row samples、全扫描 UNIQUE distinct temporary value digests 最多100,000，超限拒绝整个报告；数值范围配置最多1024字符。规则按 stage/shape 索引，单条记录仅解码字段一次，复用已有 Projection/ProjectionPayload 上限，不任意执行脚本、正则用户表达式、SQL、网络操作。完整质量报告失败时不返回部分成功。接口需额外限制序列化请求/响应、授权字段和数据保留。

## 血缘、终态证据及 GC 候选

`RunLineageV1.assemble(run,trustedExpectedPolicyDigest,report,trustedObservedEpoch,terminal)` 重新核验报告绑定 exact candidate，生成 deterministic evidence digest、qualityReport digest 与硬门控结果、初步 lineage references。若无 terminal，状态 NO_RECEIPT。若存在 terminal，则必须由可信 coordinator 提供实际观察 claim epoch，不根据客户端或 receipt 自己宣称的 epoch；复用 `TerminalEvidence.verifyExact(run.claim(epoch))` 核查 lane、plan、manifest、batch、sequence、epoch、kind、committed baseline/projection、checksum。

结果为 CHECKSUM_BOUND_FINISHED / CHECKSUM_BOUND_ABORTED，仅表示 checksum 与 exact candidate 一致。**这不是签名、授权、持久性或目标真实提交证明**。任何人都能构造符合校验规则的 checksum；只有真实已认证目标、实际终态及受控 durable DB checkpoint 验证才证明业务交付。若收到 checksum-bound FINISHED 而本地 hard gate 未通过，保留并显式报告 hardGateConflict；不能遮掩、不自行变更已有终态。ABORTED 与 FINISHED 的 committed baseline 语义分别保留。

`pinCandidates()` 是有类型的内容摘要 reference 候选，不是持久化 pins：当前源及目标 projection、前一成功的源及目标 projection、source/target registration、source/target model、mapping（含前一成功版本）、quality policy/report、plan/manifest、terminal receipt/committed projection。P6/P11/P13 真实注册表、snapshot storage 与 ledger 必须依据 lane/sequence、authoritative content addresses、历史配置和 receipts 实现 reference count/事务性 pin 与回收生命周期，不能用该列表直接决定删除；尚不含全局/跨任务/native DELTA source-head 等存储引用，不能宣称 GC 完整。

## 已验证

新建 `reference/BusinessQualitySmoke.java` 使用已有真实 `Catalog.plan` 生成合成办公库存 candidate；target port 若被调用立即报错。所选纯 Java 核心用当前云 JRE21 自带编译器模块 `-source 17 -target 17` 编译，实际 45 checks passed：精准的 source/target model、mapping、manifest、revision 绑定；三重复成员均计违规，Unicode VT/NBSP/U+3000 blank，策略替换拒绝，MISSING 与 NULL、WARN 与 HARD、空 shape 行数硬限制、sample cap、区间/类型错误、报告/规则序确定；checksum-only receipt 确切/旧 epoch/未来 epoch/伪造 checksum/其他 manifest 拒绝、ABORT baseline、hardGateConflict、前一投影及 GC pin 候选。并非真实 Java17 Maven/数据库/Spring/端到端业务交付证明。

在已导入 P8/P9 与 P13-A 源文件的项目根目录：

```sh
classes="$(mktemp -d)"
javac --release 17 -d "$classes" \
  src/main/java/com/eda/domain/enums/AccessMode.java \
  src/main/java/com/eda/domain/model/CanonicalTypedValue.java \
  src/main/java/com/eda/delivery/protocol/ReceiverProtocol.java \
  src/main/java/com/eda/delivery/protocol/PlatformWireV2.java \
  src/main/java/com/eda/platform/*.java \
  src/main/java/com/eda/product/BusinessMetadataV1.java \
  src/main/java/com/eda/product/LowCodeMappingV1.java \
  src/main/java/com/eda/product/BusinessQualityV1.java \
  src/main/java/com/eda/product/RunLineageV1.java \
  reference/BusinessQualitySmoke.java
java -cp "$classes" BusinessQualitySmoke
```
