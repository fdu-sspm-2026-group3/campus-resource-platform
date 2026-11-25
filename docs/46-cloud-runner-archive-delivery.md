# 官方 runner 缓存安装交付（REQ-P-014）

实现可合 `6247d4f`；前置契约 `1380463`、Make红测试 `811302f`。
仅新增归档解包入口并复用原安全unpack/架构检查；不修改Maven、应用、workflow，
不操作ECS，不注册、不启动服务、不扩大/opt权限。

主代理已报告228071396字节官方2.338.2归档SSH转运成功、服务器SHA通过，
原cached probe退出0。实际路径：
`/home/csp-runner/private/runner/actions-runner-linux-x64-2.338.2.tar.gz`。
由主代理继续使用该原归档，不重新下载。已独立核验SHA：
`baebf204307bac6193480852732f0aba2ae97b6c5597c244f4d5558390147c40`。

## 实际安装入口

在已合入候选checkout、ECS x86_64上以csp-runner执行：

```bash
make cloud-runner-import PYTHON=python3 \
  CLOUD_RUNNER_ARCHIVE=/home/csp-runner/private/runner/actions-runner-linux-x64-2.338.2.tar.gz \
  CLOUD_RUNNER_DIR=/home/csp-runner/private/runner-installed \
  CLOUD_RUNNER_VERSION=2.338.2 \
  CLOUD_RUNNER_SHA256=baebf204307bac6193480852732f0aba2ae97b6c5597c244f4d5558390147c40
```

`runner-installed`为示意：主代理选择并准备另一个当前owner拥有的**空700目录**，
其直接父目录也必须700、同owner。归档父700、文件600/400且owner为当前用户。
不能把存归档的runner目录同时作安装目标，不能覆盖已有runner或注册状态。
独立未include分支用`make -f Makefile -f scripts/cloud-tools.mk`。

入口Linux x86_64、非root；input归档绝对路径、标准版本文件名、独立SHA必须明确。
输入fd有界复制至同owner私有staging，重核复制字节SHA后受限解包并核ELF64 x86_64，
config.sh与systemd模板必须存在。全部通过后确认空目标仍同inode且权限未变，
原子替换空目录。归档不修改，安装目标仍700；失败保留原空目标和输入归档。
复跑已安装目录会拒绝非空，不能冒充幂等注册或吞错误。
无需网络；不会调用curl、config.sh、svc.sh或systemctl。

成功标记`CLOUD_RUNNER_IMPORT_COMPLETE`只表示文件安装完成。
GitHub注册token/APIauth仍缺，后续注册、服务安装和真实CI运行均未完成。
不要把probe成功、文件安装或Docker组授权记作已注册runner。

## 验证与边界

- `811302f`五项Make测试实际红于import_archive缺失：
  `/private/tmp/csp-cloud-runner-archive-red.log`。
- 实现后归档5、原bootstrap6、Python3.10语法/API3，共14项绿；
  最后归档5+兼容3再次绿：
  `/private/tmp/csp-cloud-runner-archive-final-green.log`。
- 临时Ubuntu22.04、Python3.10.12、非root归档5+兼容3共8项绿。
  Make实际import拒绝此本机arm64宿主`LINUX_AMD64_RUNNER_REQUIRED`，这是有效门禁；
  不绕过该门禁，不声称本地CLI x86_64安装已通过。
  `/private/tmp/csp-cloud-runner-archive-real.log`。
- 本机已核官方228MB归档的解包核心另外验证输入SHA、tar安全及amd64 ELF，
  临时600副本/700目标安装；这是核心函数证据，不替代ECS完整Make入口。
  `/private/tmp/csp-cloud-runner-archive-core-real.log`。

```bash
make -f Makefile -f scripts/cloud-tools.mk \
  test-cloud-runner-archive test-cloud-bootstrap test-cloud-python-compat \
  PYTHON=/private/tmp/csp-workflow-tools/bin/python
```

未重复UCG、AGENTS.md未修改，node_modules未提交。
ECS实际安装由主代理执行；本轮不介入已开始的v0.4.2应用构建和部署。
