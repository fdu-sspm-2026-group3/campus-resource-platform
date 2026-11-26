# GitHub 仓库管理就绪核验契约（REQ-P-013/014/015）

只读交付，不注册runner、不修改GitHub设置、不部署云应用、不索取凭据。
顺序：本契约 → Make真实HTTP/文件边界红测试 → 最小核验脚本 → 三项落地清单。
docs63由主writer占用，本线使用docs64契约、docs65交付清单。
原docs20/23的规则不重写；本轮清单引用当前CI、docs46与现Make入口。

`make cloud-repo-readiness` 读取 GH_TOKEN；也可使用
`CLOUD_REPO_TOKEN_FILE` 指定仓库外当前用户私有700目录内600/400文件。
不调用交互登录、不读/输出Git凭据、token、API原始响应或变量值。
仓库固定为现有REPOSITORY；请求仅官方api.github.com的GET，禁止重定向。
无需token时输出JSON稳定码GITHUB_AUTH_REQUIRED并退出非零，不发API请求。
结果schemaVersion=1，每项state为ready/blocked/unknown；所有ready才repoReady=true。
401/403/404/超时保持unknown与稳定码，不把平台隐藏资源当已配置。

核验：main/develop保护质量门禁、非作者review相关设置、禁止force/delete/admin绕过；
CODEOWNERS仍有占位时blocked。若只有ruleset保护，本最小工具不能推断classic
protection结果，需要人工查看有效规则，输出unknown，不改现有规则。
远端develop工作流GET确认push develop后quality gate触发test、csp-cloud标签、
CLOUD=1/ENV=test、生产quality+publish/main可信tag产物与production环境接线。
工作流检查只证明接线，不等于真实部署成功或生产准出。
仓库/环境Variables只输出必需键是否存在，runner只输出online匹配数量。
test无required reviewers；production有reviewers、防self-review、禁admin bypass，
只允许v* tag。配额/可见性限制保留真实unknown，禁止改成审批前移伪通过。

只读fine-grained token：所选仓库Metadata/read（自动）、
Administration/read、Actions/read、Contents/read、Variables/read、Environments/read
（环境Variables读取权限不同于仓库Variables）。列表按官方各端点page上限读取，
页上限耗尽保持unknown，不把截断结果当完整核验。
一次管理落地token另需Administration/write（保护/环境/注册token）、
Variables/write；若使用环境Variables另需Environments/write；仅若需推develop/
CODEOWNERS才Contents/write，通过PR保护流程。
无需admin:org、packages/write或长期把管理token放runner；runner消费另外的一小时
registration token，文件路径与管理PAT分开，现Make注册入口不输出值。

核验脚本不负责写管理设置；清单压缩为①保护+owner②生产环境③注册runner+vars
并用现Make入口核验。管理员仍需真实非作者review身份与有效production reviewer，
凭据本身不能创造这些授权或绕过GitHub产品限制。
