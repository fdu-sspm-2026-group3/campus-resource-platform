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
3 fix(web-shared)：共享UUID及认证意图/设备请求兼容。
4 fix(web-admin)：空间及通知模板调用兼容。
5 fix(web-student)：通知已读/偏好调用兼容。
6 chore(repo)：HTTP上下文测试进入身份网页必需门禁。
7 docs(docs)：真实测试、部署、浏览器及公网验收结果。

按scope逐块提交，保留红绿记录；验证所有受影响页面行为、类型/构建、
静态和分支提交规范，并执行一次UCG Quick。新测试标签固定候选，
通过现有Make隔离test部署，不改main、不移动旧标签、不生产发布。
最终必须实际看到浏览器登录和注册表单，不能用HTTP200代替渲染验收。
