# 公网HTTP页面兼容修复

2026-11-27用户反馈服务器IP入口无法访问、点击没有反应。
公网HTML/JS/CSS与API响应正常，Chrome实际打开登录页后无表单，已复现白屏。
登录和注册共享意图模块在初始化时直接调用crypto.randomUUID；
该方法在公网HTTP非安全上下文中不可用，localhost测试未覆盖此差异。
通知模板、空间写入、本人通知及设备日码请求也有同类无保护调用。

REQ-D-018、REQ-P-014、REQ-M1-013；沿用当前注册改版功能分支及持续修复授权。
不改变接口、权限、数据库或幂等语义。共享UUID工具优先使用randomUUID，
缺少该方法时使用HTTP下可用的crypto.getRandomValues生成标准v4 UUID，
不降为Math.random。替换无保护调用，保持原意图键的稳定重试行为。
无随机源时明确报错，不提交不可靠请求。HTTPS依然是正式使用的配置要求。

预期提交顺序：

1 docs(docs)：记录真实白屏与修复边界。
2 test(web-shared)：禁用randomUUID复现登录/注册渲染与意图失败。
3 fix(web-shared)：共享UUID及请求追踪键兼容。
4 fix(web-admin)：认证意图兼容。
5 fix(web-shared)：设备请求兼容。
6 fix(web-admin)：空间及通知模板调用兼容。
7 fix(web-student)：通知已读/偏好调用兼容。
8 chore(repo)：HTTP上下文测试进入身份网页必需门禁。
9 docs(docs)：真实测试、部署、浏览器及公网验收结果。

按scope逐块提交，保留红绿记录；验证所有受影响页面行为、类型/构建、
静态和分支提交规范，并执行一次UCG Quick。新测试标签固定候选，
通过现有Make隔离test部署，不改main、不移动旧标签、不生产发布。
最终必须实际看到浏览器登录和注册表单，不能用HTTP200代替渲染验收。

### 本机修复与冻结候选

禁止randomUUID后原17项测试13失败、4通过，真实复现登录/注册初始化、
通知模板与已读/偏好操作错误。改用共享安全UUID后17项通过，
全部业务页面在相同HTTP能力限制下114项通过，另有9项认证/UUID门禁，
本轮共123次测试执行（包含认证重复覆盖）；类型检查和构建通过。
UCG Quick已执行，无有效问题和可确认结论，不计为审查通过。
候选本地测试版本为v0.4.10-http-test，标签在本条提交后固定；
后续部署与真实浏览器结果另记，旧版本和失败保留。

### 实际交付

ECS正常Make部署退出0，运行`v0.4.10-http-test`，固定源码
`1b2541be376ba213cf482f48c8ce5fa385b49bed`。独立Make核验八健康、
六同SHA、四watch当前提交/自身令牌/active、设备摘要和共同M1地址通过。
Chrome实际显示登录账号/密码/按钮及注册四字段，双向入口点击跳转通过。
公网HTML/JS/CSS与本机构建逐字节相同，既有学生账号登录/me200、
非法注册400均符合schema，未创建新账号或输出凭据。

原本地7f94bf4跨admin/shared，提交检查失败。仅重做未推送提交，
共享工具、认证意图、设备请求分别提交；红测仍早于实现，Husky正常，
已推送历史与不可变标签保持，产品树与原部署源码完全一致。
分支提交检查通过，重做时HTTP认证组39项通过，不重复计入原123项。
原相对NODE_OPTIONS导致类型检查失败及公网复验Python缺yaml保留；
去掉测试预加载后类型/构建绿，使用现有Python依赖环境后公网复验绿。
未重跑Java或宣称单次完整verify。UCG空结果/unconfirmed仍不计通过。

部署私有证据在`/home/csp-runner/private/http-v0410-1b2541b`，
本机公网摘要在`/private/tmp/csp-http-public-final.json`。
无凭据交付摘要见[验收证据](evidence/public-http-fix.json)。
访问http://123.249.117.84/login或/register；旧页可强制刷新。
375px和登录后完整浏览器业务仍未验，HTTP入口仅为隔离test展示。
