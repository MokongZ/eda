# P9-B：受限映射草稿 DTO 与规范化存储编码

**阶段状态**：纯Java编译/反序列化构件；非Spring JSON绑定、注册表、数据库、权限或真实目标交付验收。持久注册、发布与历史恢复由P7/P9应用层实现及验证。

`MappingDraftV1` 使用明确records：`source` / `target` 为 `ModelDraft(modelId, entities: List<EntitySpec>)`；`mappings` 为 `List<EntityRules(shape, rules)>`；每条 `RuleSpec(targetField,sourceField,operation,onMissing,onNull)`。P8现有显式实体形状/字段定义复用，编译时调用实际P9 `LowCodeMappingV1` 检查源/目标形状一致、规则覆盖每个目标字段、类型转换、NULL与缺失策略以及模型/配置总量。COPY同时支持同名复制和rename；仅允许COPY、TRIM_ASCII及已有8种明确scalar转换。操作DICTIONARY/CONSTANT、缺失策略DEFAULT及任意脚本不暴露在此DTO，不影响已有P9内部引擎能力。

`MappingDraftV1.encode(draft)` / `decode(bytes)` 返回 `Compiled`；`draft()`和`mapping()`不可变，`bytes()`防御性拷贝，`digest()`直接为编译后实际mapping.version digest（源/目标模型和所有规则内容寻址）。

## 规范编码

UTF-8严格长度前置（nullable形状字段的null固定长度-1，空/非规范字段由既有model/key约束拒绝），大端固定长度4字节count，布尔精确0/1，enum按名字。依次编码magic/version字符串、实际编译mapping digest、源模型、目标模型、每shape规则；模型形状按实际Shape全序，字段和规则按名字排序。严格限制输入及输出256KiB、每字符串和每列表计数、多形状聚合字段数；输出流每次写入前检查最终大小，以免仅在生成超大数组后拒绝。解码必须UTF-8合法、计数/枚举/版本合法、无尾随字节、可编译、mapping digest完全一致，最后重新编码逐字节相等：同义但不同序的wire亦拒绝，而乱序管理DTO可正常规范化。

应用层必须在JSON反序列化**之前**限制实际请求体/并发/深度/未知字段策略，不能仅靠DTO构造器；校验真实配置权、允许的源和目标业务字段/shape scope、预览授权和实际源版本。持久注册须保存immutable exact bytes + mapping digest及模型digest，事务CAS发布、保留历史binding；读取时decode并核对DB记录digest与当前正确授权的历史版本后才可交给P6冻结。不要将可序列化DTO当做真实字段数据/来源授权/DB事务验证。

## 烟测

编译依赖当前真实P8/P9 Java实现与既有P5/P6纯核心（正常Java17环境）：

```sh
javac --release 17 -cp "$classes" -d "$classes" \
 src/main/java/com/eda/product/BusinessMetadataV1.java \
 src/main/java/com/eda/product/LowCodeMappingV1.java \
 src/main/java/com/eda/product/MappingDraftV1.java reference/MappingDraftV1Smoke.java
java -cp "$classes" MappingDraftV1Smoke
```

云端JRE21 compiler module `-source 17 -target 17` 编译后31项check通过：乱序DTO相同wire与digest、严格roundtrip与防御性副本，三shape含关系的原identity保留、精确trim/rename/整型/布尔、缺失与NULL，禁用操作和策略、错误模型或规则、wire版本/digest/长度/UTF-8/尾随/截断/非规范顺序、超限编码/解码拒绝及不可变定义。仍不是实际Java17 API、Maven、Spring/Jackson DTO绑定、PostgreSQL或真实映射发布验收。
