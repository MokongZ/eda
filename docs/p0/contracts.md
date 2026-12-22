# 输入、身份与低代码规则契约 v1

[设计](design.md) · [验收样例](../../tools/p0/cases.json)

本契约用于 P1 以后的实现和测试。模拟源只提供原始业务输入，平台接入适配器负责构造以下内部信封。禁止直接将事件投递给旧 ZIP 接口。

## 1. 接入

连接器类型声明支持的模式、认证、分页、稳定版本及删除语义。实例提供 endpoint、credentialRef、scope 和限额。工厂按实例返回会话，提供 probe、discover、readPage(scope,cursor)、close。readPage 返回 items、next、sourceVersion、范围完整性声明；同一窗口版本变化则重新拉取或降级为不完整。推送入口按认证身份反查项目、实例和允许范围。调度、手动、外部推送共用批次登记。

```json
{
  "contract": 1, "project": "A", "instance": "tasks", "scope": "main",
  "stream": "Task", "channel": "PUSH", "kind": "EVENT",
  "batchId": "b1", "schemaVersion": "task-v1", "complete": false,
  "count": 1, "records": [{
    "eventId": "e1", "revision": 1, "operation": "UPSERT",
    "container": "default", "externalId": "T1",
    "payload": {"task":{"id":"T1","project":"A","reqRef":" R1 ","state":"open"}}
  }]
}
```

- 项目、实例、范围、流、容器、外部 ID 六元组是来源身份。流代表对象类型及固定数据范围。缺失或空白身份拒收。编号大小写保留。项目用授权映射确定，正文不一致则拒收。模拟需求库是多项目来源，先按授权拆分项目；先拉取 /v1 两页，再拉取 /v2 四页。两个窗口分别完整发布，禁止逐页发布。详见 [执行规范](../p0.1/execution.md)。
- 批次键为 (project, instance, scope, stream, batchId)，事件键为 (project, instance, scope, stream, eventId)。相同键和相同规范化内容返回首次收据，同键不同内容报冲突。规范化按 UTF-8、对象键排序、保留数组顺序和类型，计算摘要时排除传输时间及重试计数。事件内容不含外层批次标识。
- 先校验类型和授权，再查收据。布尔值、浮点数和数字字符串均不能充当版本号。revision 按来源身份单调递增。旧版本记为过期，不覆盖当前值。同版本同内容去重，不同内容待核对。无可比版本的事件进入复核。多个通道共享同一身份时必须声明权威顺序，禁止按到达时间抢占。
- 新推送接口拟用 POST /api/v1/instances/{id}/batches。新收据 202，重复 200，未授权 401/403，键冲突 409，格式错误 400，语义矛盾 422，超限 413/429。返回 receiptId、batchId、status、traceId。202 只确认持久接收。
- 原始载荷保留字节、格式、来源时间及摘要，标准快照只存转换结果。旧 ZIP 必须核验 metadata.json 的 batchId、scopeKey、recordCount、partCount 和实际分片；未明确完整范围的旧输入禁止推断删除。上传目录须绑定批次，禁止执行时重新选最新目录。

| kind | 合法操作 | 缺少旧记录 | 前进条件 |
| --- | --- | --- | --- |
| FULL | 同范围完整集合 | 仅完整且有效时允许差集删除 | 末页已到、范围版本一致、分片与数量匹配、无阻断或隔离、删除阈值通过 |
| DELTA | UPSERT 或带身份的 DELETE | 保持原值 | 逐条处理并持久化异常，缺口解决后推进连续应用位置 |
| EVENT | 带事件 ID 和正整数版本的 UPSERT 或 DELETE | 保持原值 | 记录去重和顺序决定，冲突不更新当前版本 |

FULL 禁止混入显式删除。空全量默认待确认。DELTA、EVENT 的 DELETE 保留身份及墓碑，UPSERT 要求完整对象，首版不接受局部补丁。同批对同一身份同时更新和删除视为冲突。源端软删属性单独映射。缺字段、类型不合、枚举未知属于记录问题，隔离时保留上一有效值。

## 2. 映射与关系规则

```json
{
  "model":"Task@1", "mapping":"task-map@1",
  "fields":[
    {"from":"task.id","to":"externalId","required":true},
    {"from":"task.reqRef","to":"requirementCode","functions":["trim"]},
    {"from":"task.state","to":"status","dictionary":{"open":"PENDING","closed":"DONE"}}
  ],
  "relation":{"rule":"v1","from":"Requirement@1","to":"Task@1",
    "type":"IMPLEMENTED_BY","cardinality":"1:N",
    "all":[["project","eq","project"],["code","eq","requirementCode"]]}
}
```

示例路径供页面展示，发布时编译为稳定字段 ID 和版本。先取值、转换、校验，再按来源身份生成实体版本。缺失、null 和空串分开处理，默认值只对显式指定的情况生效。条件树支持 all、any 和受限比较函数，空键不匹配。首版禁止脚本及外部调用。校验目标类型、重复赋值、未知函数、循环依赖和基数后才允许发布。

关系从需求指向任务，一项任务至多对应一条需求。以变更前后两个匹配键查询同项目候选。零项待匹配，一项建立证据，多项进入冲突。先校验两端有效性和权限，再应用人工排除与锁定，冲突裁决进入复核。锁定优先于自动规则，端点删除则关系失效并保留裁决历史。删除单个规则的证据后若仍有其他依据，保留有效边。

草稿预览与执行复用同一求值器。预览固定脱敏样例和规则版本，不写正式数据。发布生成不可变定义和依赖清单，运行记录实际采用的版本。回滚通过新发布记录引用旧定义，按范围重算。来源字段改名须确认，单条缺失不改变结构版本。
