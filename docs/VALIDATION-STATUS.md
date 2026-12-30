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

## 必须继续完成的真实验收

1. 可访问项目依赖的 Java 17/Maven 环境：先运行 mvn test，再处理所有编译、单测和集成失败。确保 H2 与受控 PostgreSQL、模式迁移和回滚验证。
2. 具备授权的 DOORS 9.6 非敏感测试模块与 DXL 环境：核对完整属性/关系/层级、不变快照与删除语义。当前原生 TSV 不能证明完整覆盖或关系身份，真实 adapter 及权威 v2 parser 未实现；OSLC 需随后独立对照。
3. AirEdge InternalDataReceiver / DataObjectFramework 的实际 SDK、接口和受控测试环境：实际映射与权限、幂等、fencing、回执、恢复、取消、终态必须以真实接口验证。当前本地 fixture receiver 不是实际 SDK。
4. 生产上线安全门：端点完整幂等、跨进程存储协调和生产迁移、全局预算与 SLO、故障注入、百万记录受控基准。没有真实证据前，不启用业务写入。

参阅 README.md、EDA-V5-R3-design.md 与 doors-dxl-fixture.md。
