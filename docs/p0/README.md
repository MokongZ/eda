# P0 总体设计与验证记录

[项目](../../README.md) · [路线图](../roadmap.md) · [能力矩阵](../capabilities.md)

**结论：同机新环境复现与真实 HTTP 验证通过。** 模拟源尚未接入 Java，后续平台功能仍需分阶段验收。

| 交付 | 阅读入口 |
| --- | --- |
| 架构、领域、库表、事务、权限、兼容与回退 | [总体设计](design.md) |
| 插件接口、输入与删除边界、映射与关系求值 | [契约 v1](contracts.md) |
| 菜单、角色、三条操作路径及错误反馈 | [静态线框与走查脚本](screens.md) |
| 场景 1–6、A–E 的输入及预期 | [固定样例](../../tools/p0/cases.json) |
| 两个 HTTP 模拟源及接收替身 | [sim.py](../../tools/p0/sim.py) |
| 独立于业务代码的契约参考测试 | [test_contract.py](../../tools/p0/test_contract.py) |

## 本地复现

在仓库根目录运行。需要 JDK 17、Maven 3.8+，模拟源仅需 Python 3.9+ 标准库。首次 Maven 构建需要可用依赖仓库。无需商业客户端和真实凭证。

```sh
mvn test
python3 -B -m unittest discover -s tools/p0 -v
python3 -B tools/p0/sim.py
```

完整 Python 测试使用两个自动分配的回环端口并在退出时关闭。手动启动固定使用 18101、18102，另开终端执行以下命令。仅绑定本机，不含生产鉴权，禁止对外暴露。

```sh
curl -sS 'http://127.0.0.1:18101/requirements?page=1'
curl -sS http://127.0.0.1:18102/events
curl -sS -X POST http://127.0.0.1:18102/send/e1
curl -sS -X POST http://127.0.0.1:18102/send/e1
curl -sS http://127.0.0.1:18101/inbox
curl -sS -X POST http://127.0.0.1:18101/reset
curl -sS http://127.0.0.1:18101/inbox
```

需求源每页一条，next 从 2 到 4，末页为 null。模拟推送端将指定事件发送至固定接收替身。两次 e1 应记录两次原始投递，去重由接入层承担。发送 e2、e3 可制造旧版本迟到。reset 后 inbox 应为 []。源数据只读，重启同样复位。18101 的 /failure 返回 503，/quality 和 /quality/clean 分别返回含两条异常的样例和修复后的对照组。Ctrl+C 关闭两个服务。

## P0 历史验证记录（最新结果见 [P0.1](../p0.1/README.md)）

同机新建临时目录，仅复制 pom.xml、src、tools，逐项比对一致。未复制 target、数据库、快照或运行配置。重新创建 Python venv（无 pip），为 Maven 和测试 JVM 单独设置 user.home，复用本机 JDK、Maven 和离线依赖缓存。重新编译 74 个主源码和 5 个测试源码文件。未验证其他机器或空依赖缓存。

Java 17.0.12、Maven 3.8.8、Python 3.9.6。Maven 未在 PATH，使用本机 Maven 缓存离线执行。因 Mockito 自挂载受限，以测试依赖中的 Byte Buddy 1.14.16 显式启动 javaagent。P0.1 已在 pom.xml 配置测试代理，复现时不再传入本地 JAR 路径。

```sh
mvn -o test
(cd tools/p0 && python3 -B -m unittest -v test_contract.Contract)
```

| 验证范围 | 实测与限制 |
| --- | --- |
| Java / H2 | 8 项通过，覆盖哈希、差异、快照、采集、MockMvc 上传及路径安全。没有运行 PostgreSQL 迁移 |
| 契约参考 | 7 项通过，覆盖删除、跨项目同号、事件重复与乱序、版本引用、隔离、匹配、内存 HTTP 请求。未验证生产实现 |
| HTTP 监听 | 授权重试后，随机回环端口实测通过，Python 合计 8/8。另以独立进程启动 127.0.0.1:18101、18102，四页顺序正确，e1、e1、e2、e3 均返回 202 且收件顺序一致，故障接口返回 503，重置后为空，SIGINT 退出码 0，两个端口均停止监听 |
| 后续阶段 | 场景 5、6、A–E 中涉及正式发布、下游交付、血缘、业务基线、方案迁移的结果是验收目标，未执行平台端到端验证 |

## P0 关闭条件与 P1 入口

运行验收通过，随后进入 [P0.1 设计加固](../p0.1/README.md)。三条静态走查中的重复收据、异常隔离和人工锁定分别留到 P1、P2、P3 做页面实测。进入 P1 后，首个工作项为上传任务绑定不可变批次，验证连续上传、重复收据及并发冲突。
