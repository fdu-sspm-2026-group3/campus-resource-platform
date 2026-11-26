# M3 的 M1 地址配置修复契约（REQ-P-014）

基线485365273f0616932458e5fd884798ebb21f56da；独立分支修配置缺失，
不修改v0.4.5-closeout-test、不部署或故障注入、不改服务API、权限、PIT或数据库。
现有M3 application.yml已读取M1_BASE_URL，本修复使Compose实际注入，
与M2共享默认http://m1-seat:8080/api/m1/v1及显式覆盖值。

配置来源仍为已受限cloud.env（owner、700父目录、600/400文件）；将现有
M1_BASE_URL加入云白名单并在渲染前校验。空值与缺省使用Compose原默认。
允许HTTPS，HTTP仅回环/localhost、m1-seat服务名、RFC1918 IPv4内网。
必须为/api/m1/v1路径（允许末尾/）；拒绝URL凭据、query/fragment、空主机、
公共HTTP、链路本地/元数据地址、非法端口、空白及反斜线，不日志输出URL原值。
HTTPS仍沿用现有端点安全规则；实际内网地址是否属于目标bridge由部署操作者核验。

先提交Make红测：真实docker compose config默认/覆盖、真实私有env读取及完整
configuration→render（仅密钥目录依赖隔离），再最小fix，最后交付文档。
测试不启动云服务；共享字段同时改变M2/M3，故障代理必须透传GET及非本run请求。
生产仍保留main可信tag/digest及人工审批，不将本test验收作为生产准出。
