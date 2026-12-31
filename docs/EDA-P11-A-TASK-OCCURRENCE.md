# P11-A：统一任务版本与触发实例身份

**阶段状态**：纯Java任务定义、手动/定时/Push触发实例身份与版本描述符，未接入实际调度、持久队列、预约数据库、Push端点、原生DELTA或目标交付。P11-A参考逻辑只允许完整快照 `FULL_REFERENCE`，不将其称为source-native DELTA。

## 任务定义 / 身份

- `Definition` 固定任务逻辑 ID、真实路由（含物理目标及partition）、来源/目标/业务模型/映射/可选关联版本content digest、允许的触发类型及对应配置；自动任务使用受信配置的服务主体，手动任务用真实已认证操作主体。禁止旧 `offline-fixture-v1` 目标。
- `familyDigest` 保留逻辑任务路由、自动服务主体、稳定producer命名空间；已有任务的family不能重新绑定另一物理路线、主体或producer。模型、规则、映射、注册版本、定时间隔变化形成新内容版本，而非重新签发相同触发实例。强制历史留存和发布CAS仍属于P7/P11持久注册。
- `Identity` 只用于构造稳定查找键，**不表示授权、有效新触发或预约成功**。手动以taskId+认证actor+有界外部幂等key计算；定时以taskId+确切UTC秒；Push以taskId+稳定producerId+source+scope+messageId计算。按域隔离三类触发；密钥/明文messageId不写入Candidate，hash不是secret/auth。
- **相同实例不随版本或请求内容变化而产生另一key**；另计算descriptor digest，绑定任务版本/物理lane/执行主体以及具体证据。相同key而descriptor不同是CONFLICT，禁止自动另开任务，先核对历史精确预约。
- `p6IdempotencyKey` 是64位hex，满足P6已有输入语法。但P6只在lane+主体范围去重，并不足以处理版本或路由变更。P11必须额外提供全局、持久 unique task occurrence claim（逻辑taskId及触发key），事务内冻结descriptor、任务版本/授权/身份/route及原预约ID；未知提交按此唯一实例查询。**先认证主体并按历史任务授权，再查询/返回原实例的存在性与状态；先查原实例再验证新鲜度/当前定义不等于绕过授权**。已预约的旧事件仅在原冻结定义与当前权限下恢复，不准因当前版本更新、过期或未知提交重算新实例。持久claim须同时保存精确计划发生UTC时刻或已验证PushEvidence（或不可变证据locator+完整digest），在任何source read之前冻结，不以Candidate摘要代替原来源证据。

## 具体触发边界

| 触发 | Identity | 新触发验证 / 唯一证据 |
|---|---|---|
| MANUAL | taskId+真实actor+raw idempotency key 散列 | 16–128字节限定字符，真实app授权，descriptor不保留raw key |
| SCHEDULE | taskId+绝对UTC秒数 | 固定UTC秒级锚点，60秒至30天间隔，对齐、非未来、最大lateness≤30天。非cron、无本地时钟/DST隐式转换；两个相同本地钟面但不同offset为两个明确UTC发生时刻 |
| PUSH | taskId+稳定producer+source/scope+messageId 散列 | 来源与producer注册精确匹配、非未来及有界age、受信producer verifier认证精确完整观测证据（消息ID、source reg、ordinal/revision、物化snapshot与覆盖digest、capture），拒绝缺失/复用/历史数据改标。内容变更不产生新key而需冲突核对 |

受信 `ActorVerifier` / `ProducerVerifier` 是应用层鉴权与来源历史验证契约，必须由服务端可信组件实现并在持久预约、各次读/写之前复核；不得来自公开DTO、宽松测试替身或客户自声明。纯实现不验证真实TLS/签名、覆盖权威性、完整快照物化、消息nonce历史、动态撤权。

## P11 后续完整接线 / 前置验收

1. P6真实 Java17/Maven、PostgreSQL/Spring HTTP及可靠交付验收；P7动态授权、注册版本/物理目标识别与历史绑定通过；P8/P9/P10配置发布版本与映射/来源观测一同冻结。
2. 设计并测试持久任务发布、触发实例、任务队列和P6预约的唯一原子链接；若跨事务，需通过outbox/明确中间状态及exact lookup恢复未知提交，不准在source read后补去重。手动/定时/Push皆统一进入P6。多worker采用持久leases、fencing、lease expiry和真实CAS时钟；不无限重试、不静默跳过积压。
3. 持续调度前先验证幂等墓碑/归档及GC pin策略、硬限额/backpressure、历史绑定留存、due窗口和恢复/补跑策略；P6有限1000预约/lane不是生产调度容量。调度枚举必须有界分页并持久推进cursor，稳定UTC occurrence id贯穿重启/补跑；本模块刻意不实现实际scheduler。
4. Push必须原子认证producer与完整边界，保存不可变输入观测（或可验证定位及完整digest），拒绝乱序/未授权数据，消息ID跨重启精确去重；同ID异payload隔离而非重复写。若最终支持原生DELTA，来源head游标推进必须与完整物化快照、覆盖/tombstone及lineage证据同事务，独立于每个目标checkpoint；现阶段仅FULL参考。
5. 测试真实普通库存/供应商/商品，实际DB/HTTP验证多worker、重启、重复定时及push、失败、撤权、超限、版本更新冲突、exact receipt与无重复业务写入。未完成这些门，不宣称P11集成或平台最终验收。

## 本地回归

先按主工程reference指南编译现有P6核心到 `$classes`，用正常Java17 JDK：

```sh
javac --release 17 -cp "$classes" -d "$classes" \
 src/main/java/com/eda/product/BusinessTaskOccurrence.java reference/BusinessTaskOccurrenceSmoke.java
java -cp "$classes" BusinessTaskOccurrenceSmoke
```

云端仅有JRE21 compiler module，`-source 17 -target 17` 编译与62项纯Java烟测通过，不代表Java17 API或真实Maven、调度/Push/数据库通过。测试包含同实例重建、版本/路由/主体/producer更换冲突、稳定UTC发生时刻、DST明确offset、边界/过时/未来、同消息ID异内容、producer/来源范围/注册偏差、鉴权否定与不可变性，覆盖全部三种触发但不运行实际任务。
