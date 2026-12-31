# P10-A：普通业务跨源关联纯计算构件

**阶段状态**：结构化规则、严格类型匹配、受限候选关联与安全的一致性边界；未接入 Spring、持久模型发布、物化 source head、实际目标交付，不是 P10 平台整体验收。

## 输入与安全边界

- 服务端受信 `SourceSpec` 确定逻辑源、精确 scope、content-addressed 注册版本；模型支持2–8个被规则明确引用的不同源范围，规则32条，每个复合键最多8个字段。配置仅允许精确选择容器、资源类型、字段名、标量类型、基数、缺失/未匹配策略，无表达式执行。
- `Vector` 是完整的不可变 `FullReferenceObservation` 集及 capturedAt、覆盖证据digest、可选共同 epoch 标识；每个源必须确实覆盖预期的全部范围。框架提供的 `EvidenceVerifier` 必须为受信的服务端实现，分别验证真实覆盖、整个逻辑来源历史和整个向量的共同 epoch；digest 本身不是权威证明。独立 `verifySourceHistory` 必须向受权持久来源历史认证实际producer、精确ordinal/revision/采集时间/覆盖及epoch证据/投影digest，拒绝历史任意ordinal的revision复用与伪装成新采集时间的旧观测。历史缺失或不可用必须拒绝，不以相邻基线比较替代全历史验证。P10-A 不实现/声称验证器、源原生 DELTA、跨源事务快照或真实授权。
- 校验完整源集合、注册版本、不超过配置的 freshness/skew 时窗（上限7天）、逐源 ordinal/采集时刻不回退；同 ordinal 的revision/projection digest/覆盖证据/epoch不允许漂移，新 ordinal 不可复用上一 revision；旧模型版本不能用于新规则。上游须实现 `verifySourceHistory` 的持久存储与完整鉴权，不能仅对比相邻revision或宽松证明标签；测试用历史验证替身仅证明否定结果会隔离，不能证明真实权威历史。
- 匹配依据严格的 STRING、INTEGER、DECIMAL、BOOLEAN 类型及 canonical digest；整数不等于同文本字符串或 decimal。显式 NULL 或 MISSING 不能匹配，容器/资源类型精确选择，基数限制 ONE_TO_ONE、ONE_TO_MANY、MANY_TO_ONE（无隐式多对多）。不合法类型、数据歧义、策略拒绝、时间/范围漂移、预算超限均整体隔离。
- 跨源实体以 source+scope+原Key带域散列区分，边以 modelId、ruleId、两端身份确定稳定ID，版本与完整向量独立 pin。在同模型版本下按确切先前成功状态计算增删；不改变原资源、字段、端点，不自动把派生关系转成可交付业务 projection。
- 输入向量总行40,000，payload总64 MiB，扫描200,000，候选边10,000；不构造无界笛卡尔积，先校验基数与总边上限，再生成。

## 输出状态及后续接线要求

| 类型 | 含义 | 能否写入目标 |
|---|---|---|
| Applicable | 真实受信 verifier 确认共同epoch后，生成完整边候选及相对给定旧基线的增删，包含 modelVersion、vectorDigest、完整immutable vector和priorDigest | **仍不可直接写**。应用层必须使用唯一确认的成功基线进行持久CAS并冻结独立 derived partition |
| Proposal | 无共同epoch或未证实一致的异步向量，只返回候选新增及未确认缺失数量，不返回破坏性删除列表/可应用完整状态 | 否；不推进物化head、目标checkpoint |
| Quarantined | 结构、时间、完整性、版本、类型、基数或预算校验未通过 | 否；无部分输出 |

P10-A 输入为 raw reference projection + 声明式字段规则，不伪造P8/P9映射和模型版本。真实mapped projection接线前必须把精确P8模型/P9映射版本digest绑定进已验证的持久来源证据并与P10关联版本同run冻结。P10-A 不实现异步多向量删除确认窗；保守阶段一律禁止由异步观测触发目标变更。真实 P10 待 P7/P8 模型注册及授权、P9映射、P10持久source vector和derived projection身份/血缘、P6统一运行器固化及实际DB CAS/恢复测试。模型/规则版本变化须显式迁移，禁止隐式删除或重解释历史边。必须记录真实权威共同 epoch 或批准的 durable 多向量确认协议（后续设计），不能把同时间窗口误称为一致快照。

## 可复现测试

普通合成ERP商品和供应商；无真实业务账号、外部系统或数据库。

```sh
# 先按主工程 reference/README 编译 P5/P6 核心到 $classes
javac --release 17 -cp "$classes" -d "$classes" \
 src/main/java/com/eda/product/BusinessAssociation.java reference/BusinessAssociationSmoke.java
java -cp "$classes" BusinessAssociationSmoke
```

云端只有 JRE21 compiler module，通过 `-source 17 -target 17` 编译和烟测；不是 Java17 API/Maven 完整验证。测试含稳定ID、不同模型隔离、复合键、重复输入、共同epoch允许变更、异步无破坏性、缺源/错误范围版本/覆盖/ordinal/时间、缺失与NULL、强类型、基数、多候选、预算与不可变输出。
