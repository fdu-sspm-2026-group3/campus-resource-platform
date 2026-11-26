# 云非root操作用户准备与state移交契约（REQ-P-014）

cloud-operator-prepare显式root、Ubuntu22.04 amd64和CLOUD_OPERATOR_USER：
创建或核验非系统账号、独立/home/<user>、bash、0700home，加入已存在docker组，
loginctl enable-linger。只操作该账号，不安装包、不迁state、不启runner/watch、
不改root SSH或sudo。已有home非该用户owned或符号链接、UID0/10001/系统用户拒绝。
幂等重复执行不改变UID/home，不递归chownhome。

cloud-state-transfer单独显式root与CLOUD_STATE_TRANSFER_USER，当前无mutation：
只打开既有state700目录和deploy.lock600普通单链接文件，用相同inode非阻塞flock，
校验目录和锁owner一致为root或目标用户，再仅chown这两个对象给目标用户。
锁忙拒绝，锁不存在拒绝，不创建/删除/替换锁，不递归遍历state。
RSA/receipt仍UID10001独立700/600不迁，用户环境文件迁移由主代理显式安排。
所有cloud部署/apply/watch之后用同一用户和state路径，不能混用root旧操作。

序列：contract(infra) → test(ci)（真实Linuxuseradd/home/docker membership；
systemd仅transport替身；实际flock busy/inode与内层秘密不变红）→ feat(ci)
（shell准备及Python同inode移交）→ docs(docs)（Make实测与准确操作参数）。
