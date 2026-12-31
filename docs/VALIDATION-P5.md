# P5 交付与实测记录（2026-12-31）

基线 f29cd872955326e9ca0c0b1d45e7c3486457821b；GitHub tree 的 119 个 blob 已逐文件验证，101 个旧副本内容相同、18 个以 GitHub 最新内容覆盖，所有变更均在独立临时副本。未推送、未部署、未修改用户原工程。

## 设计与复审

- P5-A：R1 4H/3M，R2 0H/0M；代码独立 R1 0H/5M、R2 0H/1M、R3 0H/0M；post-success consumer 增量复审 0H/0M。
- P5-B1：独立 SQLite 目标设计 R1 3H/2M，R2 0H/0M；代码 R1 1H/3M，R2 0H/0M。
- P5-B2 架构：R1 4H/3M，R2 0H/0M，具体迁移、注册、core 接线仍待实施。
- P5-B2-P0 Java 纯协议：设计 R1 2H/2M，R2 0H/0M；代码 R1 1H/2M，R2 0H/0M。

## 已运行

- Python 3.12 参考源/目标和 post-success mapper 单元：31 个测试通过。实际本地 SQLite 源/业务目标、loopback HTTP、CSV manifest、不可变 revision/观测、权限、绝对超时、关系差分/hash oracle、目标 staging/幂等/回滚/关系 FK/重启 reopen/并发 fence/terminal replay/错误回执均已执行。
- Java JDK21 可用 compiler module（无独立 javac 可执行文件、缺失 --release 17 对应 platform signatures）。实际执行 `java -m jdk.compiler/com.sun.tools.javac.Main -source 17 -target 17` 编译选定通用 wire 类和 smoke runner；运行 50 个 assertion checks 通过，Class 文件 major=61，Python 独立编解码/摘要 12 个 golden vectors 匹配。并非 JDK17 runtime 或全 Maven。
- 后置消费者当前实际测试仅使用独立 oracle 作单元输入；未运行真实 EDA Java API change response。

## 未运行和真实阻塞

- 最新 f29cd87 的 Maven 3.9.11 离线 `mvn -o test` 真实失败在依赖解析（Spring/JUnit 等不完整）。此前 Maven Central 网络访问被政策拒绝，不绕过。完整 `--release 17` 编译也因精简 runtime 不支持该 release 失败。尚未运行 EDA Spring Boot、JUnit、H2/PostgreSQL 事务和真实本地 conformance JAR 八个 run。
- B2-P0/P1/P2/P3 为新增通用 Java 构件和独立真实目标测试（详见下文第二里程碑）。真实 Spring 应用接线、实际 PostgreSQL/JDBC CAS、真实跨进程历史 registry 恢复、源权威 FULL/native DELTA、生产迁移和应用内两个异构目标验收仍未完成。参考层 P4/P5 见下。
- 不要求厂商 DOORS 或 AirEdge SDK 作为平台验收门，按需独立集成。

验收脚本和分层设计详见 reference/README.md 与 EDA-V5-P5-PLATFORM-ACCEPTANCE.md。**本轮不是全 EDA 平台完工声明。**

## 第二里程碑 P1/P2/P3（继续自主演进）

- P1 设计 R1 3H/3M→R2 0/0；代码 R1 1H/2M，R2 新发现 1H（目标已提交且发起者撤权的协调），R3 0H/0M。实际 Java planner 45 checks，测试替身接收器用于验证 pure planner/authorization/confirmation state，不宣称真实 DB。
- P2 设计 R1 2H/3M→R2 0/0；代码 R1 0H/5M→R2 0H/1M→R3 0H/0M。**实际 Java planner→本地二进制严格 HTTP v2→两个独立物理 SQLite DB lane** 22 checks，真实标量值、投影一致、提交后丢回复协调、接管/旧 fence 拒绝、取消、映射升级/no-op、跨 lane/漂移拒绝、终态/实际投影 reopen 均实测。另 5 raw binary/HTTP/DB negative tests 通过。两个 DB 同一引擎，未实现第二异构目标引擎。
- P3 设计 R1 4H/3M→R2 0/0；代码 R1 1H/2M→R2 0H/0M。PostgreSQL-only `JdbcPlatformLedger` 与 `PlatformStoredCodec` **实际编译**，17 项独立 manifest/投影 codec/完整转换检查通过，7 SQLite DDL 结构 checks 通过。**未执行 PostgreSQL JDBC 语句、事务/墙钟/CAS/租约或真实迁移**，H2 暂不支持此 ledger；不能把 SQLite 结构验证当作 Pg 方言证明。历史 immutable registry/进程重启后冻结 run 恢复与真实应用接线在 P3 时仍开；P4 新增恢复构件但实际 Pg 恢复仍待运行。

第二里程碑阶段证据：Python 共 43 tests；Java wire 50 + planner 45 + HTTP→SQLite 22 + stored codec 17 checks；12 独立跨语言固定向量一致。JDK21 compiler module -source17/-target17 class major61，非真正 JDK17/完整 Maven。此前云端 Maven 依赖未下载和网络策略拒绝事实仍未改变；未绕过。


## 第三里程碑 P4/P5（持续演进）

- P4 design R1 4H/3M→R2 0H/0M；code R1 2H/2M→R2 0H/0M。实际 `PlatformRecoverySmoke` 17 checks；retained in-process historical binding/control flow，不是实际 Pg restart。新增 JDBC durable ledger history/精确恢复和 guarded localhost empty Pg reference acceptance，编译通过，未运行（缺真实驱动/数据库）；不可声称 PostgreSQL 方言、事务、租约、CAS、重启验收。
- P5 design R1 2H/3M→R2 0H/0M；code R1 1H/4M→R2 0H/0M，修复新建根目录项持久化、跨目标 batch ID 语义、idle epoch 不变量、重复/变造观测、文件信任模型和字段断言。
- 实际 `PlatformFileTargetSmoke` 25 checks，独立文件目标；跨 JVM 文件锁与 stale fence、rename 前后故障、终态重开/取消/no-op；不等于物理断电/HA。
- 实际两个异构 source/target 路径 `run_two_path_conformance.py` 60 checks：CSV→Java file source→planner→atomic file target；SQLite→Java authenticated HTTP source→planner→SQLite HTTP target。四个完整观测 6/7/1/0 变更：实际标量 quantity、稳定键、新旧关系 note、删除/创建、重复 apply、source auth/路径/完整性拒绝、实际两目标最终投影 reopen 一致。这里的增量是完整快照差分，不是原生 DELTA 或生产权威证明。
- 最终日志附带全部实测命令结果；真实 EDA conformance JAR、PostgreSQL ledger、Java17 完整 API/Maven 仍未通过。现有 Spring app 仍用原 fixture delivery，无新公共 accept/持久幂等预约/注册授权端点；这是下一阶段接线前必须解决的明确缺口。无厂商依赖或真实业务数据。

**本轮代码的独立静态评审均 High 0 / Medium 0；未运行的验证门不因此自动关闭。**

### R3 最终实际回归汇总

- Python 44 tests passed。
- Java wire 50 / planner 45 / HTTP SQLite target 22 / stored codec 17 / recovery control flow 17 / file target 25 / two path 60 = 236 assertion checks passed（不同层次；不是 JUnit 测试数），12 independent cross-language golden vectors matched。
- JDK21 runtime compiler `-source 17 -target 17` 编译完成，class major 61；没有 `--release 17` platform API 验证。完整 Maven exact baseline + patch 仍未运行，基线离线 Maven 实测失败在依赖解析。
- 实际 Pg acceptance 未执行；P5 完整源码和相对最新 f29cd87 的 patch 仅在隔离副本中验证。没有发布、真实业务数据或用户原项目修改。
