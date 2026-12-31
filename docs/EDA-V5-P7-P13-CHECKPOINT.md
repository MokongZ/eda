# EDA 通用平台：P6–P13 产品化阶段交付 / 验收清单

准确基线：`MokongZ/eda main 6b1df8f5b3d8c767825c7dcd638e5a09b3ebeaae`。P5 37个交付文件及完整153文件经 GitHub blob SHA逐个核对一致。本次在独立副本演进，不提交、不推送、不部署、不使用厂商真实 SDK 或真实业务数据。P6 R1另行交付，本累计补丁包含P6及后续差异。可选增量补丁仅用于**精确P6 R1已应用**的源码；不要先应用累计再应用增量。

## 一、阶段成果及剩余验收门

| 阶段 | 已实际实现（源码） | 证据 / 未完成条件 |
|---|---|---|
| P6 | 默认关闭的Spring参考请求入口、持久预约/原子冻结、精确幂等、取消、同plan恢复和终态；迁移阻断遗留未完成P5 | 参考构件回归、PG harness编译；完整Java17/Maven、实际Pg事务、Spring HTTP端到端未跑；新旧统一任务/历史UI仍未完全实现 |
| P7-A | PostgreSQL追加式受控路由注册、独立物理profile ACL、不可变配置指纹、每请求重建catalog、无IO的注册/列表、真实管理API | 20 profile检查、3结构测试；实际Pg注册/交付 harness编译未执行；已注册参考文件/loopback HTTP profile可配置，任意新endpoint、配置热更新、正式凭证管理及动态撤权P7-B未实现 |
| P8-A | 已授权完整观测上的metadata、类型/缺失/NULL计数、版本化纯模型及字段预览、metadata-only Spring接口及UI；1并发、1MiB响应cap | 10 metadata service检查、P8/P9合计60纯检查；实际源权限、真实JSON/Spring未验；禁止返回未经字段ACL批准的原始值；真实 JDBC/REST schema discovery、独立模型CRUD未完成 |
| P9-A/B | 低代码严格scalar规则引擎、规范版本化模型映射、bounded canonical draft codec、P7持久映射历史/active指针、HMAC短时预览确认、持checkpoint锁复核源谱系/有效期/待处理任务、发布CAS；UI草案编辑/预览/发布 | codec31、preview token12、2结构测试、真实Pg发布/旧计划恢复harness编译未跑，实际Spring/Jackson/浏览器未验；受控管理子集不含字典/常量/DEFAULT，纯引擎支持并保持key/关系；P9-B不允许历史版本重激活，避免ABA |
| P10-A | 普通业务严格类型复合键关联、1:1/1:N/N:1、required source vector、历史防重放、相干epoch候选或异步proposal-only | 58纯检查；可信来源历史实际验证/多源物化向量/持久关联版本、真实主应用map+join+交付未接线 |
| P11-A | 稳定手动/UTC定时/Push触发ID、固定任务版本、同发生实例重启去重和冲突证据 | 62纯检查；实际任务定义持久发布、全局预约、service actor动态撤权、scheduler/Push endpoint、强一致来源物化和游标推进、保留策略及自动调度未实现，因此不启用 |
| P12-A | 实际静态控制台：登录本次内存token、授权profile/注册路由、metadata、映射草案/预览/发布、手动任务/状态/恢复/取消、血缘 | JS syntax + 22局部mock DOM检查；非真实浏览器/HTTP验收。P7-A static ACL，无长效token存储，严格CSP。动态会话、完整模型/关联/任务/质量/审计页面与真实浏览器闭环未完成 |
| P13-A/B | 版本化hard/warn质量与精确血缘证据纯构件；实际本地账本元数据查询/API/UI，标明 NOT_EVALUATED | 45纯检查；P13-B 读取本地验证数据并限并发。质量尚未在真实freeze前持久拦截，审计/GC pin/指标/告警/运营需接线；不宣称已完成认证终态或质量合规证明 |

这不是最终产品验收通过。用户报告本地69原有Maven测试通过；本轮真实云端依赖解析失败，JRE21 compiler module 只能验证source/target17语法/字节码，不代表真实Java17或Spring完整编译。最终从空class目录重新编译所有无外部依赖的platform/product及reference构件通过，54 Python tests、536 Java reference检查（含真实本地HTTP/SQLite+原子file两条路径）、12个独立跨语言golden vectors、22 Node mock-DOM状态检查及JS syntax全通过。Guarded PostgreSQL harness编译，但未执行；Spring代码与HTTP JUnit未能完整Maven编译/执行。PG/Spring/浏览器生产门不得用静态Review替代。

## 二、数据库和环境边界

P6/P7/P9 的版本迁移为**明确受控测试草案**。依次在独立PostgreSQL测试库事务内应用 P5 `V2-P1-DRAFT.sql`（经独立验证并安装 P4 schema marker）、`V2-P6-DRAFT.sql`、`V2-P7A-DRAFT.sql`、`V2-P9B-DRAFT.sql`；所有旧worker和旧二进制必须停止，不得用旧版本在已升级数据库继续写入。P7-A 不导入、猜测静态P6已存在route，迁移要求尚无route；若已有P6业务计划，先完成原验收后重新设计安全迁移/版本转换。P9-B migration和 `mapping-management`开关必须匹配。静态P6应用禁止在含 P7 schema 的DB启用，以防绕开物理profile ACL。任何不完整marker、配置漂移、物理目标冲突、配额超限、未授权、旧frozen请求或期限/谱系变化均 fail closed。未经实际DB回归，不启用生产环境。

参考配置（不是生产凭据/端点；以开发者授权的独立本地绝对路径及profile配置为准）：

```yaml
eda:
  platform-v2:
    enabled: true
    managed-registry: true
    mapping-management: true # 仅在明确安装 P9-B migration 时
    registry:
      profiles:
        - id: source-csv
          kind: SOURCE_FILE
          scope: inventory
          producer: inventory-fixture
          root: /local/private/immutable-export
          filename: r1.bin
        - id: target-file
          kind: TARGET_FILE
          root: /local/private/preprovisioned-receiver
          physical-id: local-business-file
          partition: inventory-p1
      profile-grants:
        - principal: authorized-operator
          source: business-source
          scope: inventory
          target: business-target
          source-profile: source-csv
          target-profile: target-file
```

普通用户不能自行提供URL、文件路径、SQL或凭据；可信管理员预注册profile给精确主体+logical source/scope/target的使用授权，同时配置原有API token exact grant/role。profile使用ACL还会在实际运行、状态、metadata、映射和血缘查询时检查，不只是注册。HTTP reference profile限数值loopback、预配置port、认证secret环境变量引用，实际接收器应预先建立且绑定route；file source为受信不可变完整观测帧（不是随意用户上传CSV），file target需先创建私有lane-bound状态。静态frame固定单版本，真实动态原始CSV/JDBC连接器和metadata仍需P7-B实现。没有真实网络端点或商业授权依赖。静态身份/ACL修改需重新加载配置；热切换/live撤权generation/正式session机制仍未来门。

控制台路径：同受控实例的 `/platform-ui.html`。只允许GET精确三个data-free静态资源，所有真实API仍原filter认证。秘密不进入本地/会话存储、不放URL，页面内存token清空及失误状态隔离已测试。参考部署仅HTTPS，或既有 `fixture-mode` 的本地loopback实际auth。不要暴露公网。

## 三、映射发布流程与版本历史

1. 选择授权route并读取字段metadata；UI的“生成草案”是建议，不自动批准源类型或目标字段。混合类型必须显式定义；原始值预览关闭。
2. 用户编辑配置，底层使用明确 source/target ModelDraft 及 per-shape RuleSpec；management subset为 COPY/重命名/ASCII trim/严格字符串、整数、小数、布尔转换与ERROR/OMIT/NULL用于missing/null。拒绝未声明形状、非法类型、默认常量/字典/脚本；整观测映射原子失败，不过滤身份，不改变关系端点。
3. 预览令牌绑定精确 principal、lane、active mapping、draft digest、source reg/ordinal/revision/完整projection digest、mapped projection digest和期限。HMAC仅在本进程、最长300秒；重启或其他replica必须重新预览。不是认证令牌，不输出日志；API始终独立ACL。
4. 发布前重新读取源并独立算输出，与令牌常量时间核对。持注册guard→checkpoint锁，检查后锁PG实际时钟与已成功的source lineage；拒绝待冻结预约/未终态plan和active CAS冲突。新请求在持checkpoint锁时重新检查P7/P9 active版本，旧catalog不能开启新任务。已冻结run仍复用原历史mapping；已经成功的目标projection不重新诠释。历史definition不可变，256KiB/版本，8MiB原始全局总和、512历史版本硬上限，无隐式删除。P9-B禁止历史非active版本指针重激活（防ABA）；等价逻辑调整需显式新版本/未来generation方案。
5. 实际run会重新验证完整声明映射，预览不是未来数据快照/成功交付担保。未执行真实PostgreSQL验收，仍保持默认关闭。

## 四、P10–P13 详细实现契约

- [P8/P9 typed model & mapping](EDA-P8-P9-CORE.md)
- [P9 management draft canonical codec](EDA-P9-B-MAPPING-DRAFT.md)
- [P10 association & provenance](EDA-P10-A-BUSINESS-ASSOCIATION.md)
- [P11 stable task occurrence](EDA-P11-A-TASK-OCCURRENCE.md)
- [P13 quality & lineage](EDA-P13-A-QUALITY-LINEAGE.md)

Pure helper tests证明约束计算，不证明服务器真实来源权威、任务durable预约/原生DELTA/质量门执行或审计持久化。P10 暂不启用真实多源目标写入，因为没有完整可信source-history resolver及原子物化vector；异步只给proposal、不由缺少一条关联推导删除。P11 自动调度暂不启用，因为P6预约保留有限及任务全局claim/动态service actor尚欠，不能静默耗尽1000个reservation。P13质量将来必须在预约/冻结事务固定经授权expected policy digest，检查hard门及证据后才可写目标，纯helper绝不被自动等同认证策略；P13-B local ledger lineage明确显示 `VERIFIED_LOCAL_LEDGER`+`NOT_EVALUATED`，不重认证远端receipt或暴露payload/actor/key。

## 五、本地真实构建和可重复验收

先确认本地Java17、Maven和项目依赖正常，执行：

```sh
java -version
mvn -version
mvn clean test
mvn package
python3 -m unittest discover -s reference -v
node --check src/main/resources/static/platform-ui.js
node reference/platform_ui_smoke.js src/main/resources/static/platform-ui.js
classes="$(mktemp -d)"
javac --release 17 -d "$classes" \
 src/main/java/com/eda/domain/enums/AccessMode.java \
 src/main/java/com/eda/domain/model/CanonicalTypedValue.java \
 src/main/java/com/eda/delivery/protocol/ReceiverProtocol.java \
 src/main/java/com/eda/delivery/protocol/PlatformWireV2.java \
 src/main/java/com/eda/platform/*.java src/main/java/com/eda/product/*.java \
 reference/Platform*.java reference/Business*.java reference/Mapping*.java
java -cp "$classes" PlatformWireSmoke > "$classes/goldens.log"
python3 reference/verify_wire_goldens.py "$classes/goldens.log"
python3 reference/run_wire_http_conformance.py --classes "$classes"
python3 reference/run_two_path_conformance.py --classes "$classes"
for suite in PlatformPlanningSmoke PlatformStoredSmoke PlatformRecoverySmoke PlatformP7ProfilesSmoke PlatformMetadataSmoke BusinessMappingSmoke MappingDraftV1Smoke MappingPublicationSmoke BusinessAssociationSmoke BusinessTaskOccurrenceSmoke BusinessQualitySmoke; do
  java -cp "$classes" "$suite"
done
java -cp "$classes" com.eda.platform.PlatformFileTargetSmoke
```

仅在用户授权的**完全空、一次性、数值localhost** Pg database `jdbc:postgresql://127.0.0.1:<port>/eda_ref_<unique>` 运行下面各项；每项需不同库，不能复用或对生产DB执行。通过本地环境变量 `EDA_REF_PG_URL`、`EDA_REF_PG_USER`、`EDA_REF_PG_PASSWORD` 提供测试连接，不将密码放命令行或记录日志。每次准备新库后更新环境变量。

```sh
# P6 Pg + real SQLite receiver test (separate empty database)
python3 reference/run_p6_pg_acceptance.py --classes "$classes" --driver /local/path/postgresql-driver.jar
# P6 actual Spring HTTP + PG + file target (another empty database)
EDA_P6_HTTP_ACCEPTANCE=true mvn -Dtest=PlatformP6HttpAcceptanceTest test
# P7-A Pg enrollment + real file path (another empty database, new nonexistent private fixture dir)
java -cp "$classes:/local/path/postgresql-driver.jar" PlatformP7PgAcceptance docs/migrations /tmp/eda-p7-unique-fixture
# P9-B Pg registry + mapping publish version + old historic run + actual file target (another empty database)
java -cp "$classes:/local/path/postgresql-driver.jar" PlatformP9PgAcceptance docs/migrations /tmp/eda-p9-unique-fixture
# P7 actual Spring HTTP, static shell, authorization, metadata, enrollment, real delivery (fresh empty database)
EDA_P7_HTTP_ACCEPTANCE=true mvn -Dtest=PlatformP7HttpAcceptanceTest test
# P7+P9 actual HTTP draft preview/publication + second mapped delivery and old exact receipt (fresh empty database)
EDA_P7_HTTP_ACCEPTANCE=true EDA_P9_HTTP_ACCEPTANCE=true mvn -Dtest=PlatformP7HttpAcceptanceTest test
```

Pg harness实际DDL/数据会写入该明确空测试库，合成结果留给用户检查；file状态位于新测试私有目录。Spring测试只在精确环境变量开启时执行，平时 Maven 编译包含该测试、默认跳过；本轮环境无法执行完整 Maven，必须本地真实过编译门。真实浏览器测试需在通过上述HTTP门后，打开受控localhost控制台，按页面完成配置→发现→映射→发布→预约执行→血缘，并独立核对业务目标，不只看HTTP状态。

## 六、最终验收仍需的连续工程工作（不宣称P13目标已完成）

1. 先以当地真实Java17/Maven + PostgreSQL实测解决全部确切编译/事务/HTTP错误，固定已通过的版本；完整依赖或本机/可授权构建计算机是当前硬阻塞，不能用JRE21和SQLite结构测试冒充。用户现有69测试为自己本地报告。
2. 与当前管理入口贯通真实普通MySQL/JDBC数据源、REST源、CSV上传/版本发布、独立真实PostgreSQL目标与REST事务/幂等业务接收端；配置经安全endpoint策略与凭据管理，源权威FULL/native DELTA分别证明。配置管理热发布、正式会话、动态撤权及全历史兼容。
3. P10 多源完整证据vector、权威历史/覆盖/一致性、业务关联规则发布和原子物化，在真实应用中与P9映射版本和目标checkpoint贯通。
4. P11 持久task/occurrence claim，在授权service actor和保留/配额/恢复策略下接入Pull自动调度及Push；严格source head/cursor与完整物化原子性，重启/补跑/失败测试。
5. P12 浏览器产品验收：模型/关联/任务/质量全套页面、实测配置普通ERP/PLM/MES业务系统无需改代码。P13 持久quality策略和硬门、全链审计、剩余GC pin/数据质量审计/运营指标/告警，以及真实性能/安全/故障演练。到此再宣称整个P13产品目标完成。

所有阶段已经完成独立设计/现有实现的高、中问题修订与复审；**复审清零适用于已交付具备范围，不证明上述未完成事项。**
