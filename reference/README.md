# 通用参考验收（P5-A / P5-B1）

仅限隔离本机、普通库存合成测试数据。无第三方 SDK，无真实业务数据，无生产部署，使用 Python 3 标准库。文件是可复用参考实现和面向 **本地实际 EDA API** 的验收脚本，不是第二套 EDA 核心。

## 1. 本地参考模块

```sh
cd reference
python3 -m unittest discover -v
```

两种输入：严格版本 manifest CSV；SQLite 关系型事务 + 鉴权 HTTP 单响应快照。真实目标 business+staging+ledger SQLite 数据库；直连、鉴权 HTTP 传输。测试创建独立临时数据库，不改动已有文件。

## 2. 实际 EDA 应用 conformance（需要真正构建环境）

在可使用 Java 17 和已授权 Maven 依赖的环境执行现有应用的测试、打包：

```sh
mvn test
mvn package
python3 reference/platform_conformance.py --jar target/eda-0.1.0-SNAPSHOT.jar --keep-dir /tmp/eda-reference-acceptance-unique
```

`--keep-dir` 必须为不存在的安全 ASCII 路径，保留合成数据库和启动日志以便核对；省略参数会销毁临时目录。脚本启动新的本地 EDA 进程并使用独立 H2、snapshot、drop、唯一 scope 和精确 grant，不使用测试鉴权绕过。没有连接现有应用的选项；上传不能确认时停止且不自动重传。参考目标由脚本创建，与 EDA fixture 数据库独立。

脚本成功状态 `PASS_REFERENCE_FIXTURE_THEN_POST_SUCCESS_CONSUMER_ONLY` 只代表既有 R3 fixture 应用和**后置参考消费者**链路，不是核心实际业务交付。具体必须检查每个 runId、snapshot 链、change 数量、hash、有序 identity、目标收据。只有 resolver/mapper/receiver 接入 Java coordinator 且实际异构目标通过原子事务和检查点恢复门，才能认定通用平台实际闭环。

P5-B2 核心改造设计见 `docs/EDA-V5-P5-PLATFORM-ACCEPTANCE.md`。DOORS、AirEdge 均为可选厂商连接器，不是平台前置条件。


## 3. B2-P0 Java 纯协议与跨语言向量

本模块未接线到 EDA；无外部依赖。优先使用完整 Java 17 JDK：

```sh
# 从仓库根目录运行，不写入项目原始文件
classes="$(mktemp -d)"
javac --release 17 -d "$classes" \
  src/main/java/com/eda/delivery/protocol/ReceiverProtocol.java \
  src/main/java/com/eda/domain/model/CanonicalTypedValue.java \
  src/main/java/com/eda/domain/enums/AccessMode.java \
  src/main/java/com/eda/delivery/protocol/PlatformWireV2.java \
  reference/PlatformWireSmoke.java
java -cp "$classes" PlatformWireSmoke > "$classes/goldens.log"
python3 reference/verify_wire_goldens.py "$classes/goldens.log"
```

若环境仅有 JDK compiler module 而不支持 --release 17，可有限地使用
`java -m jdk.compiler/com.sun.tools.javac.Main -source 17 -target 17` 替换编译命令；
这仅验证语法及目标字节码，不验证真实 Java17 API 或 EDA Maven 依赖。

## 4. 实际 Java planner → 二进制 HTTP v2 → 两 SQLite DB lane

使用完整 Java17 JDK 优先；在编译上一节文件时追加：

```sh
javac --release 17 -cp "$classes" -d "$classes" \
  src/main/java/com/eda/platform/PlatformPlanningV2.java \
  src/main/java/com/eda/platform/ReferenceHttpTargetV2.java \
  src/main/java/com/eda/platform/PlatformStoredCodec.java \
  src/main/java/com/eda/platform/JdbcPlatformLedger.java \
  reference/PlatformPlanningSmoke.java \
  reference/PlatformHttpIntegrationSmoke.java \
  reference/PlatformStoredSmoke.java
java -cp "$classes" PlatformPlanningSmoke
java -cp "$classes" PlatformStoredSmoke
python3 reference/run_wire_http_conformance.py --classes "$classes"
```

如果只有精简 JDK compiler module，可按上一节替换为 `java -m jdk.compiler/com.sun.tools.javac.Main -source 17 -target 17`，仅语法/字节码层面试验。
真实 HTTP→SQLite runner 自建并销毁两个 local target DB，不读取任何真实业务库，token 随机且只交给本地进程，故障注入仅作用于受控参考目标。**与原 EDA Spring/Maven 进程无接线**。PostgreSQL ledger 本轮只有编译、纯 codec/投影检查和 SQLite 结构 sanity；不要运行草案 migration 到真实业务 DB。真实测试环境准备好后再设计并执行显式版本化 migration 与端到端事务验证。


## 5. P4 恢复构件 / P5 两种源和真实目标机制

在已编译上一节 classpath 基础上追加：

```sh
javac --release 17 -cp "$classes" -d "$classes" \
  src/main/java/com/eda/platform/PlatformResumeCoordinatorV2.java \
  src/main/java/com/eda/platform/ReferenceFileTargetV2.java \
  src/main/java/com/eda/platform/ReferenceObservationV2.java \
  reference/PlatformRecoverySmoke.java \
  reference/PlatformFileTargetSmoke.java \
  reference/PlatformTwoPathSmoke.java \
  reference/PlatformPgAcceptance.java
java -cp "$classes" PlatformRecoverySmoke
java -cp "$classes" com.eda.platform.PlatformFileTargetSmoke
python3 reference/run_two_path_conformance.py --classes "$classes"
```

同样可使用前述精简 JDK compiler 替代命令，仅便于参考环境运行。文件目标必须位于受信私有 POSIX 目录，其父目录预先存在且持久；必须支持 file/root-dir/parent-dir fsync、atomic replace、跨进程文件锁。无非原子降级。文件源由受信发布器按固定名称不替换、不可修改地发布；读取前后 path attrs 只是 best-effort race detection。两条参考链路每次自建并清理普通库存合成环境，不访问现有数据库或业务系统。**实际可运行参考路径不等同 Spring app 数据面。**

## 6. 仅在实际授权 PostgreSQL 测试环境执行

P4 JDBC 参考验收需要真实 Pg JDBC jar 和已准备的 **完全空、可废弃** 测试数据库，限定
`jdbc:postgresql://127.0.0.1:<port>/eda_ref_<unique>`。
由测试者通过本地环境变量 `EDA_REF_PG_URL`、`EDA_REF_PG_USER`、`EDA_REF_PG_PASSWORD` 提供，不将凭据写入文件/日志。
只有确认数据库独立且空，并批准初始化，才执行：

```sh
python3 reference/run_pg_wire_acceptance.py --classes "$classes" --driver "/local/path/to/postgresql-driver.jar"
```

runner 写入该空 DB 的 schema 和合成数据，测试结束保留 DB，独立 SQLite 目标自动清理。不要对原有数据库或生产执行。本轮仅编译该 Java runner，环境没有授权 JDBC driver/PG，未执行。现有 EDA Spring/H2/PostgreSQL 应用接线、公开幂等 accept、真实 native DELTA authority、生产 scale/HA 仍开放。
