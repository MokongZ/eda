# Gate 13 运行与回归说明

## 操作与恢复

- 控制台更换、编辑幂等键或重新预约时会清除旧任务。退出时中断本页请求并放弃迟到的响应。浏览器取消等待不保证服务器撤销已收到的操作。
- 断线后先选原路由，点击“找回未完成任务”。`GET /api/platform/v2/requests/pending` 接收 source、scope、mode、target，返回零或一条未完成请求。观察员和操作员可以读取授权范围内的任务。旧的 pending-reservation 端点仍只返回 RESERVED。
- RESERVED 可由原发起者按原键继续，或由操作员取消。FROZEN 表示已有冻结计划且尚未确认终态，可能已经在目标生效。先核对回执。执行仍要求原发起者同时具备 INGESTOR 和 OPERATOR 权限。
- OBSERVER、INGESTOR、OPERATOR、SOURCE_ADMIN 可列出同时通过业务范围和连接配置授权的路由。注册仍需 SOURCE_ADMIN，发布还需要 OBSERVER。
- 运行、预览与元数据查询按授权路由读取映射。恢复额外加载对应序号的版本。启动校验仍遍历全目录。内存缓存最多 32 个编译结果，不缓存授权判断。

## 配置

映射发布在单实例下默认使用临时密钥，重启后需重新预览。跨实例部署需设置 `eda.platform-v2.multi-instance=true` 并为每个实例从密钥管理系统提供相同的 `EDA_PREVIEW_KEY`，值为 32 个随机字节的 64 位十六进制编码。开启多实例映射管理时缺少密钥会阻止启动。密钥轮换后重新预览。请勿提交真实密钥。

`eda.platform-v2.retention` 控制通道预算。默认保留最近 10 条已消费计划、最新成功计划、未完成计划及它们引用的投影。活动区限额为 1000 个请求、1000 个计划、2000 个投影和 128 MiB 编码载荷。取消记录与窗口外已结束的历史按独立归档额度计算，默认 100000 条请求、计划和投影合计，编码载荷 1 GiB。

**归档为同库逻辑分层。** 保留历史记录及外键供幂等回放和血缘查询，不搬迁或删除物理数据。统计不含索引、数据库行开销、WAL 等。额度按通道计量，不能用来代替磁盘监控。容量统计仍涉及历史表聚合，大规模部署前需压测。冻结时在同一事务内检查预算，超限回滚。已冻结任务仍可恢复和确认。

观察员可在控制台查看通道容量或调用 `GET /api/platform/v2/capacity`，参数与 pending 相同。任一指标达 80% 即返回 warning。达到上限前需核实数据库空间、备份和保留要求，再调整预算。禁止直接清除幂等键、回执或基线。

## 本地验收

使用 Java 17、Maven、Python 3、Node.js 和 PostgreSQL 17。以下脚本适用于 Unix 环境，启动独立临时集群，随机使用回环端口，为每组建立空库，完成后关闭并移除临时集群。不会连接已运行的业务数据库。驱动参数填写本机 PostgreSQL JDBC jar 的路径，Maven 不在 PATH 时用 --mvn 指定。

```sh
mvn test
node reference/platform_ui_smoke.js src/main/resources/static/platform-ui.js
(cd reference && python3 -B -m unittest discover)
python3 -B reference/verify_local_pg.py --pg-bin /Library/PostgreSQL/17/bin --driver "$PG_JDBC_JAR"
```

本次常规 Maven 通过 69 个，2 个条件测试单独运行。PG 脚本通过 P6 HTTP、P7 HTTP、P7 启用 P9 映射三组，另通过账本、请求、注册、映射共 70 项 JDBC 检查和 13 项确认令牌检查。控制台模拟通过 27 项，Python 通过 54 个测试。未进行真实浏览器、多节点负载均衡或长期压力验收。
