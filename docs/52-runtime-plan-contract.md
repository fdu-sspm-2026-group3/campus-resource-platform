# REQ-X-013 runtime 计划与接线候选约定

基线 `f03c225295e3ef752f2c00228058687aea9e2bab`；2026-11-25 用户授权。
归属 docs/10 的 I-01，沿用持续授权，逐块真实提交，不等待重复确认。
写集仅 scripts/contracts、tests/contracts、新 docs52；不改主 Makefile、
CI、业务实现及六服务契约。依赖仍为现有 PyYAML 和 Python 标准库。

本增量先登记本工具输入及验收约定，再独立 test(ci) 红测 →
feat(ci) 计划生成 → test(ci) 验收与接线红测 → feat/ci(ci) →
docs(docs)。每提交≤400行、正常 hooks。原静态门禁失败不得以工具测试
通过替代；不改 enum、不升级比较基线、不忽略 breaking。

## 计划生成

Make 候选目标 `contract-schema-plan`：

- 仅 `ENV=test`，不自动启动、部署、改库、创建账号或登录。
- `CONTRACT_SCHEMA_PLAN_SOURCE` 指向仓库外0700目录中的0600/0400 JSON。
  `CONTRACT_SCHEMA_PLAN_OUTPUT` 指向已有仓库外0700目录中的新文件。
  拒绝符号链接、硬链接、仓库祖先、其他所有者和覆盖已有文件。
- 来源结构为 `version: 1`、`environment: "test"`、
  `studentHeadersFile: "/absolute/private/student-headers.json"`、
  `origins`，后者精确包含 d-identity/d-space/d-notify/m1-seat/m2-room/m3-ticket。
  每项为 HTTPS 或 HTTP loopback 的 origin，无路径、凭证、query或fragment。
- Header 文件必须是受限 JSON 对象，含非空 Bearer Authorization；
  不允许 Host、Content-Length、Transfer-Encoding 或非法Header。
  Token 仅从该文件读取，生成计划只引用文件路径，不复制或输出token。
  账号和当前权限由现有身份工具及主线程提供。
- 对六服务生成已认证200、无认证401各一项；另生成公共JWKS200及
  D-space consumer v2 rooms200。分页严格采用契约实际名称、起始页和默认值。
  不猜资源ID、日期、归属、业务计数，不发送写操作。
- URL 按 operation → path → root 的 servers 选择，通过 test origin
  解析相对server；不能唯一选定、操作不存在或200/401无schema则失败。
- 生成前核验全部输入；计划保持既有 runtime version1格式，文件0600，
  不覆盖既有计划；退出0只表示计划生成成功，没有HTTP验收结论。

## 验收与候选接线

`contract-schema-acceptance` 调用现有真实HTTP runtime，计划必填，
任何 errors/unsupported 仍按原规则非零。至少一个成功body及一个错误body
均须实际通过schema；只有401/403、空体、空计划不能称验收通过。
报告仅输出安全case ID、HTTP状态、规则位置及分类计数，不输出body或Header。
不把此目标称为全JSON Schema验证或六服务业务链验收。

独立 `integration.mk` 暴露 plan、acceptance 和 `contract-schema-ci`，
后者执行工具suite及相对origin/main的静态diff。原schema-tools.mk的
check-contract/可选ct接线保留。主线程可先用多个 `-f` 验证候选，
随后再决定include；本代理不编辑主 Makefile 或共同runner。

CI步骤候选保存在 scripts/contracts/candidates，供主线程放入现有
contract job及已授权的test验收job；不建立会自动执行的新workflow。
静态CI依赖当前tests/infra/requirements.txt，fetch-depth:0，失败不能
continue-on-error。runtime仅在明确配置受限plan时接入，缺失不伪称通过。
验收没有部署、数据库准备或凭证发行副作用。

## M2 正则分析边界

`f03c225` 相对 origin/main：84 breaking，unsupported为空。
D-space已清零；M2 70、Notify14仍在owner治理。
旧正则的每一个顶层分支在新正则中逐字保留，因此可以证明
旧语言包含于新语言：请求扩大接受域兼容，响应扩域仍破坏。
新增APPROVAL_PENDING_SYNC及CANCEL_PENDING_L1…L8是响应破坏的具体见证。
样例枚举不是任意正则包含证明；后续工具只能对严格受限的锚定顶层
分支保留形态证明请求兼容，其他pattern变化维持保守报警。
响应enum扩大、enum收窄和一般pattern改变的门禁保持不变。

## 多版本收尾增量

主 `43e4181` 已完成M2 v1/v2隔离及Notify旧错误域治理；字段比较零breaking、
零unsupported，仅代表当前工具范围通过。M2 v1保留原pattern，v2使用独立Status。
本代理不改pattern或enum规则，不用少量样例豁免任意正则。

用户进一步授权本代理独占原contract-smoke.sh：
同服务遍历数字版本文件，按每文件实际servers探测，v2不能用v1 fallback。
保留原AWK parser代码定位格式和401/403未验证分类；
每服务只做一次health探测，操作统计覆盖每个版本。
v1待实现清单继续使用原service名称，v2使用service.v2避免同路径污染；
不自动填待实现条目、不发送凭证或构造业务写body。
先新增真实socket/transport失败测试，再修改smoke；不得改原parser测试预期。

计划生成追加M2 v2 room-bookings的200/401两项，合计16项；
路径仍为/room-bookings，baseUrl从独立m2-room.v2yaml解析/api/m2/v2。
源文件结构及凭证安全规则不变。旧raw runtime允许单成功或单错误分阶段计划；
gate只在contract-schema-acceptance和ct目标环境要求两类body。
普通工具回归不得继承父Make的全局coverage变量。
