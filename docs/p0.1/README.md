# P0.1 设计加固与验收矩阵

[项目](../../README.md) · [路线图](../roadmap.md) · [状态机和连接器](execution.md) · [ER 图与表约束](schema.md) · [低代码规则规范](rules.md)

P0 验证了模拟源能运行。P0.1 重点验证项目与来源隔离、误删保护、整窗发布和历史版本引用。这里记录的 Java 行为、模拟接入和参考语义对应不同测试层。P1 仍需在持久化实现中执行相同场景。

## 评审问题与处置

| 评审编号 | 处置及边界 |
| --- | --- |
| 01、09 | [参考实现](../../tools/p0/reference.py)用授权项目、实例、范围、流加事件编号查收据。实体再区分容器和外部 ID。先校验版本类型，保留规范化内容副本 |
| 02、14 | [Java 快照入口](../../src/main/java/com/eda/store/LocalSnapshotStore.java)校验范围、数量、非空和完整性声明。[采集服务](../../src/main/java/com/eda/service/ExtractionService.java)在写变更与交付前校验删除比例。DELTA/EVENT 不走快照差集路径 |
| 03、12、13 | 两个窗口分别提交，模拟中途失败、来源版本变化和重算时裁决变化。锁定、排除、多条证据和失效顺序见规则规范 |
| 04、15 | 判断逻辑从测试分离。测试通过调用参考对象执行操作，检查收据、历史、有效关系和异常。下表标注未接入生产的部分 |
| 05、08 | 六类状态和连接器组合能力见执行规范。现有 Java 连接器 SPI 尚未换代 |
| 06、07 | 增补 ER、键、索引、迁移回退、表达式、类型、函数和集合语义，实际建表、编译器在后续阶段 |
| 10、11 | [模拟服务](../../tools/p0/sim.py)收件箱上限 1000，满时 429，重置可恢复。增加 /limited、/slow、/schema、/interrupted?page=2 |
| 16 | Surefire 从 Maven 仓库定位测试范围 Byte Buddy Agent，无需指定个人路径 |

### 兼容性决策

- Java 的 INCREMENTAL 代表对完整快照做差异计算。新文件使用 kind=FULL 且 complete=true。两个字段同时缺失时按旧格式读取，若本次将推断删除则整次失败。未声明类型的增量输入无法可靠识别，禁止通过旧接口投递。
- 暂定全局 EDA_MAX_DELETE_RATIO=0.5，恰好一半通过，超过即阻断。取值 0 禁止任何推断删除，1 仍不能放行空输入。P1 评估按实例和范围设置。校验失败不产生交付和成功检查点，已摄入的待复核快照可保留。旧接口没有人工批准按钮。
- 自定义 SnapshotStore 若未实现 validateDeletions，默认拒绝产生推断删除的运行。历史 ZIP 的原始输入仍可读。P1 实例不应复用旧版全局快照 ID 作为跨项目主键。

## 测试追踪

[输入与预期](../../tools/p0/cases.json) · [Python 测试](../../tools/p0/test_contract.py) · [Java 入口测试](../../src/test/java/com/eda/store/LocalSnapshotStoreTest.java) · [Java 服务回归](../../src/test/java/com/eda/service/ExtractionServiceTest.java)

| 场景 | 当前验证点 | 后续平台验收 |
| --- | --- | --- |
| 1–3 | test_receipt_order、test_matching、check_routes 验证重复、窗口 1、跨项目和过期事件 | P1 收据落库，P3 历史关系失效 |
| 4–5 | check_routes、test_evidence_and_lock、test_immutable_version_references 分别验窗口、人工锁定、历史引用 | P3 正式预览、发布和回滚 |
| 6 | test_lost_ack 覆盖消费者独立去重 | P4 暂停、积压、补发 |
| A | /schema 模拟正式改名 | P2 区分单行缺失和正式声明 |
| B | test_quality 验证 98 条正常、2 条隔离与禁止误删 | P2 重放恢复 100 条 |
| C–E | 固定样例及预期 | P3–P5 字段血缘、发布基线和方案迁移 |
| F、G | test_project_and_source_isolation 验项目、实例、范围、流和容器 | P1 多实例存储与权限 |
| H、I | test_empty_and_threshold、Java 空输入、阈值边界、超限恢复 | P1 复核流程与配置隔离 |
| J | test_in_memory_http 与 LiveHTTP.test_http 共用 check_routes 验断页、混版、末页发布 | P1 断点持久化与进程恢复 |
| K、L | test_receipt_order 验同键异值、低版本和非法类型 | P1 冲突审计 |
| M | test_channel_order 仅验证已统一版本域的事件 | P1 真实推拉竞争与非权威通道复核 |
| N、O | test_evidence_and_lock 验多依据、人工锁定、过期重算 | P3 并发约束与端点权限 |
| P、T | test_immutable_version_references 验发布时冻结、历史重放 | P2 持久化版本清单及函数依赖 |
| Q | test_lease 验过期及新令牌拒绝旧提交 | P1 PostgreSQL 并发事务 |
| R | test_lost_ack 模拟写入后丢确认 | P4 真实消费者幂等协议 |
| S | test_retention 从回收候选中扣除已引用项 | P5 基线外键、并发清理与物理文件 |

## 复现

```sh
mvn test
python3 -B -m unittest discover -s tools/p0 -v
```

Java 17 / Maven 3.8.8 使用本机依赖缓存以 mvn -o test 验证。Python 3.9 只依赖标准库，真实 HTTP 用例仅监听本机随机端口。离线子集可运行 `(cd tools/p0 && python3 -B -m unittest test_contract.Contract)`。当前未执行 PostgreSQL、外部业务系统或页面端到端测试。

## 验收结论

- Java 在原目录与新建空目录分别离线构建通过。新目录只复制 pom.xml 和 src，编译 74 个主源码和 5 个测试文件，11 项通过，失败、错误及跳过均为 0。
- Python 分批验证。先完成 9 项离线与 1 项真实 HTTP 测试，再增加通道顺序、租约、丢确认和保留检查，13 项离线全部通过。最后两次合并重跑因自动审批超时和断连未执行。新增检查未修改 HTTP 处理器或 LiveHTTP 用例。
- 26 个场景有固定输入、预期或阶段验收说明，不等于 26 个平台端到端测试已通过。未实现的行为按上表回归，下一步为 P1 不可变批次绑定。
