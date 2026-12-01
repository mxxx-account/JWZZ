# 受控工具调用 Agent：设计与验收

与上一阶段的区别：上一阶段保存可暂停、可恢复的准备任务；这一阶段是在同一报告上的独立只读预览，展示本次实际执行了哪些工具。这里的确认仅用于解锁复制，不保存任务、不替用户授权、发送消息或提交咨询。

## 一次执行如何发生

浏览器将关注点和模型开关发给 Java → Java 验证登录、角色和报告所有权 → 若用户勾选且开关已启用，Python 网关将固定菜单和关注点发给模型 → Python、Java 都校验模型返回的工具名列表 → Java 用已认证的用户和 URL 中的报告编号执行工具 → 浏览器显示证据、出处及待核对清单。

| 工具 | 实际行为 |
| --- | --- |
| `CURRENT_REPORT` | 读取本人血压快照的测量时间、场景、收缩压、舒张压，不返回身份、年龄、妊娠状态或完整快照 |
| `COMPARABLE_HISTORY` | 只取本人至多一条更早的合格记录。场景未注明直接返回不可比较；不同场景、不同用户的记录不能作为对照 |
| `APPROVED_KNOWLEDGE` | 只查已核对条目；返回正文转述、发布方、出处、原文章节和资料库版本 |
| `SPECIALTY_DIRECTORY` | 只列项目当前有医生入驻的科室代码，不返回医生账号、姓名，不分诊或推荐某位医生 |
| `PREPARATION_CHECKLIST` | 只将真正执行的步骤结果整理成固定模板；无证据不声称已找到，为本人核对后复制 |

### 安全与取舍

- 模型最多参与一次。它只能提出 3–5 个互不重复的白名单工具名，必须先读报告、末尾整理清单，且包含对应关注点的工具。顺序与其余可选工具由模型决定。首版采用严格 JSON 计划，不依赖特定厂商原生函数调用，也没有模型接力和自动重试。
- 模型输入只包含固定菜单与 `REVIEW`、`RECORDS` 或 `DIRECTORY`，不包含个人信息、报告编号、时间、读数、历史记录、聊天或任何工具结果。它不能传入报告 ID、SQL、URL 或额外参数。
- 报告所属用户必须是登录者。Java 在调用模型前和开始每个工具前检查；医生即使持有查看授权，也无法调用此接口。模型模式与一键草稿共用每账号每分钟 5 次模型请求的限额；本地方案不消耗模型配额。超时、无效输出、网关不可用时直接回到本地计划。
- 响应不缓存；服务日志只记录计划来源、工具名及是否有结果，不记录个人标识、读数、模型原文。运行不新增业务表，仅复用现有报告、指标、科室目录；限流计数不属于业务写入。

## 接口

`POST /api/reports/{reportId}/assistant/tools`，必须有用户会话和 CSRF 令牌。示例请求：

```json
{"focus":"RECORDS","useModel":false}
```

成功返回 `reportId`、`planner`、`steps`、`current`、按实际执行选择出现的 `history` / `knowledge` / `specialties`，以及 `checklist`。规划状态为 `LOCAL`、`MODEL`、`DISABLED`、`RATE_LIMITED`、`UNAVAILABLE`。非法参数为 400，未认证为 401（请求也需满足 CSRF 检查），缺 CSRF 或角色不符为 403，非本人或不存在的报告统一 404，不支持的报告为 409。

## 手动验收

1. 用虚构数据录入一条不填场景的血压记录并生成报告，进入「我的报告与授权 → 血压报告 → 咨询工具助手」。
2. 保持模型开关不勾选。以「看有哪些材料要准备」生成清单，展开「查看执行步骤和资料来源」，检查资料库版本和出处。「复制已核对清单」应在核对前禁用，复制后不会出现新授权或新咨询。
3. 改选「查找可一起查看的记录」，应清空旧清单；再生成时应提示本次场景未记录、不做同条件比较。切换另一份报告也不会保留上一份清单。
4. 用新版后端按原 `start_local.ps1 -WithAi` 启动后，勾选「允许模型选择工具」重新生成。成功显示「模型选了工具 · 本地执行」，不可用则显示相应本地回退状态。已有本地加密凭据仍沿用，不需要把密钥写入项目。

只验收本地路径，可在 PowerShell 7.4+ 中从项目目录运行预览（通常使用 3005 和 8085，不覆盖正常 JAR，也不启动模型）：

```powershell
.\scripts\start_fulfillment_preview.ps1 -DisableJobs -JarPath '.local-run/tool-agent-server/server-0.1.0-SNAPSHOT.jar'
```

在打开预览的终端按 Ctrl+C 即可退出。与正常进程共用本机开发数据库时建议用 InPrivate 窗口，避免 localhost Cookie 相互影响。需要使用正常启动脚本时，先关闭正常服务，再将新版 JAR 替换到 `server/target/server-0.1.0-SNAPSHOT.jar`，然后正常重启。若没有预览 JAR，可用原来的 Maven 打包步骤生成正常 JAR。

## 复测方法

- 后端：在准备好本机测试数据库后运行 Maven `test` 或 `package`，重点测试 `ReportEvidenceIntegrationTest`、`ReportToolAgentTest`、`ReportDraftModelGatewayTest`。
- Python：`python -m unittest discover -s ai_service/tests -v`，仅访问回环测试端口。
- 完整模型链路：加载现有本地数据库环境后运行 `python scripts/verify_agent_stage3.py --jar .local-run/tool-agent-server/server-0.1.0-SNAPSHOT.jar --check-tools`。它写入独立虚构测试账户及记录，并启动临时 Java/Python/模拟模型服务，结束时退出自启服务，不调用外部付费模型。
- 浏览器：预览启动后设 `TEST_WEB_URL=http://localhost:3005`、`TEST_API_URL=http://localhost:8085`，在 `web` 下运行 `npm run test:e2e -- report-assistant-stage2.spec.ts`。需已安装 Edge。

## 2026-12-01 实测记录

| 项目 | 结果 |
| --- | --- |
| Java | Maven 全量 71 项通过（MySQL 集成无跳过）；另补 3 项 Agent 单元测试并单独通过 |
| Python 网关 | 9 项通过，包含出站请求字段检查、未知工具、重复工具和工具夹带参数 |
| Java → Python → 本机模拟模型 | 通过。合法计划驱动工具执行；非法计划回退；报告数据未进入模型请求、业务数据未被工具写入 |
| TypeScript、Edge | 类型检查通过；报告助手浏览器回归 6 项通过，包含核对才能复制、切换报告清空与未记录场景不比较 |

本轮自动验证未调用真实 DeepSeek；真实模型用上面的手动第 4 步验收。预览服务在测试结束时关闭，未替换正常启动脚本使用的 JAR。
