# P8/P9 产品化核心构件（可执行的纯 Java 参考实现）

## 1. 边界

本阶段实现 P8 已授权、已固定的 **完整参考观测** 的元数据扫描、明确业务模型、受限字段预览，以及 P9 不可变、版本化的声明式字段映射和完整 dry-run。它使用已有 P5 `PlatformPlanningV2.Projection` 和 `PlatformWireV2.ProjectionPayload`。没有直接读取真实 MySQL、HTTP、CSV 源，没有公开接口、数据库 CRUD、动态模型发布、前端、实时权限撤销或生产验收；P6/P7 主应用与实际 PostgreSQL 的整合仍属于后续门槛。这里的模型、规则与摘要不能用作未经验证的来源权威证明。

### P8

- `BusinessMetadataV1.discover(FullReferenceObservation)` 以真实现有 Key 的 subject / container / resourceType / direction / relationType / targetContainer / targetResourceType 分组；不会根据 payload 推断主键或关联端点。
- 对每组统计行数、字段出现/缺失/显式 NULL 数量、所见 scalar types；保留 mixed type，不选择虚假的单一类型。空观测与空 schema 都不能证明全域覆盖或删除依据。
- `preview(observation, shape, allowedFields, maxRows)` 只返回指定字段，原始标识不返回（行 identity digest 仍属可关联信息，不是匿名化）。明确 MISSING、NULL、VALUE、REDACTED_OVERSIZE；超长字段不截断伪造。结果绑定 sourceId、scopeKey、registrationVersion、ordinal、revision 和 projectionDigest，即使内容相同也不能混淆来源。
- `Model(modelId, List<EntitySpec>)` 为批准的严格模型，不是自动批准的发现结果。每个 `FieldSpec` 声明字段名、类型、required、nullable；required 表示字段存在，不表示不允许 NULL。保留/校验显式缺失与 NULL，拒绝未声明字段、形态、类型漂移；Shape 不能更改资源键或关联端点。Content digest 包含模型 ID 及有序精确 shape/field 定义，顺序无关且不可变。
- 仅支持当前 wire scalar：STRING、BOOLEAN、INTEGER、DECIMAL、NULL（NULL-only 需明确 nullable）。DATE、DATETIME、REF、ARRAY、OBJECT 等尚未协商 wire 类型，明确拒绝，不把字符串伪装成原生日期/引用。

### P9

- `LowCodeMappingV1(sourceModel,targetModel, List<EntityMapping>)` 是有明确输入/输出 schema 的 immutable mapping。全部 shape 要一致且都有规则；全部 target field 必须显式映射；未选择 source field 仅表示规则有意不输出该字段，不改变原始观测；输出 Key、关系身份和端点保持不变。
- 每个规则声明 targetField/sourceField/operation/onMissing/onNull/fallback/constant/dictionary；缺失与显式 NULL 策略分别为 ERROR / OMIT / NULL / DEFAULT。必填目标不可 OMIT，不允许将 NULL 映射到 non-nullable 字段。
- 支持 COPY、ASCII trim（只处理 space/tab/LF/CR/FF）、严格 string→integer/decimal/boolean（不允许指数、前置+、非规范前导零、模糊布尔值）、integer→decimal、decimal→integer（必须精确，无四舍五入）、scalar→string、有限 typed dictionary、typed constant。无脚本、表达式求值、任意 SQL、隐式浮点、远端操作。日期/单位转换、复合表达式、多个 source field 的 coalesce 与通用派生业务关联由后续能力显式定义；目前 DEFAULT 是单个选择字段的独立缺失/NULL fallback，不是多字段 coalesce。
- `digest()` 绑定 sourceModel/targetModel digest、规则、操作、缺失策略、默认、常量、字典内容（按键排序）；输入对象防御性复制。每次发布必须固化完整 canonical config 和版本历史，不只保留摘要；后续持久化 registry 解析时应重新计算完整模型与规则摘要，绝不能只接受客户端提供的摘要或使用当前位置替代 frozen 历史配置。
- `map(Key, ProjectionPayload)` 兼容 P5 `ProjectionMapper`；P7+ 绑定时使用 `new MapperRegistration(mapping.digest(), mapping)`，且可信 registry 必须绑定确切 source/target model 历史内容、租户/作用域和当前授权。map 对每行进行源模型、真实编码、目标模型完整校验，输出前增量校验累计输出真实 wire bytes。
- `transform(Projection)` 全部映射成功才返回新的 Projection，过程中增量限制聚合 payload 总量。任何规则错、缺失/类型不匹配、未知字典项、超配额直接失败；不部分执行、不丢弃错误行、不生成部分删除计划。P5 Planner 本身也需要在 retained mapped list 构造时执行相同的聚合限额，不能仅依赖最终 Projection 构造器。
- `preview(observation, shape, allowedTargetFields, maxRows)` 对完整固定观测做 dry-run 和目标字段有限预览；绑定输入观测、输入 projection digest、mapping digest、输出 projection digest。不调用目标准备/写入，不创建伪造的 FullReferenceObservation，也不代表真实的生产 schema。

## 2. 安全与资源约束

本模块不拥有用户身份、权限或凭据。服务端必须在读元数据、预览源字段/映射目标字段前验证当前主体对精确 source/scope/shape/field 的授权；禁止客户端自行提供 `allowedFields` 即视作授权。页面默认不展示原始数据，不记录原始预览值；输出转义与 JSON 实际编码上限须由接口层保证，不能仅依赖本模块的预估表示预算。

限额：128 shapes、每 shape 最多 256 字段、全部最多 4096 字段/规则；20 preview rows、16 preview fields、每 value 256 UTF-8 bytes、预览表示预算 64KiB（服务端还须 enforce serialized wire cap）；单 dictionary 最多 256 entries、mapping 聚合最多 4096 entries，literal/dictionary key 1024 UTF-8 bytes，整个 mapping 配置估算上限 2MiB。上层接收 JSON 时须在解析前实行请求实体大小限制并校验 schema，防止先构建巨型对象图后才调用这些构造器。Projection 与 wire 的既有 10,000 keys / 32MiB aggregate / 256KiB per payload 限额保持，提前拒绝重复映射放大。只支持独立授权参考观测，不可把部分观测/失败/采样元数据当 FULL 或 native DELTA。

## 3. 验证（本地参考）

在项目根目录使用真实 Java17 进行实际测试；本次云环境仅有 JRE21 编译器模块，以下仅为 -source/-target 17 编译及真实参考 smoke，不等同真实 Java17 Maven：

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
  reference/BusinessMappingSmoke.java
java -cp "$classes" BusinessMappingSmoke
```

当前 smoke 实际 60 checks：办公库存合成 Item/Supplier/关系观测；metadata shape/缺失 NULL/mixed type/空观测，授权字段预览和精确来源 provenance，同样内容不同来源不混淆，超长预览值拒绝泄露，模型与 mapping digest 稳定/防御性复制，精确数值 / 布尔 / 字典 / 常量 / trim / missing vs null / fallback，非法 schema/值/规则/丢失字段/重复 shape 拒绝，无截断/隐式四舍五入，原始数据与关系端点不改动，真实既有 Catalog.plan 使用 P9 mapper、冻结准确版本与 payload projection digest 且不触发目标操作，dry-run 精确输入/输出摘要，映射 payload 放大拒绝、shape cap、原子失败。未实际执行 Spring/Maven、MySQL/真实 REST/CSV connector、动态模型数据库发布/浏览器流程；不应把这些纯参考构件标记为 P8/P9 全部完成。
