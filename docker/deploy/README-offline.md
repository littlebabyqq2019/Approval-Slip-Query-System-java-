# 离线部署说明（C 电脑无互联网）

## 1. 从 GitHub 下载镜像

在 GitHub 仓库 Actions 里找到 `Build Offline Docker Image (C computer)` 的运行记录，下载 Artifact（或 Release 附件）`approval-slip-offline-amd64.zip`。
解压后应包含：

```
approval-slip-offline-amd64.tar.gz   # Docker 镜像
SHA256SUMS                           # 校验文件
deploy/                              # 本部署目录的副本
  ├── docker-compose.yml
  ├── config.json
  └── README-offline.md
```

## 2. 拷贝到 C 电脑

用 U 盘把整个解压目录拷到 C 电脑，例如 `D:\approval-slip-offline\`。

## 3. 载入镜像

```bash
docker load -i approval-slip-offline-amd64.tar.gz
docker images   # 应看到 approval-slip-offline:latest
```

## 4. 准备运行目录

在 C 电脑上建目录，例如 `D:\approval-slip\`，放入：

```
D:\approval-slip\
├── docker-compose.yml   # 来自 deploy/
├── config.json          # 来自 deploy/，放到 data\config.json
└── data\
    ├── config.json
    ├── doc-2024.mv.db    # 往年库：从原 C 电脑数据目录拷贝，只读，不再同步
    ├── doc-2025.mv.db
    ├── 模板.docx         # 从原 dist\data 拷贝
    ├── 文件批办单.html    # 从原 dist\data 拷贝
    └── 1.lic            # 从原 java-server\data 拷贝（如有）
```

编辑 `docker-compose.yml`：
- `B_HOST` 改成 **B 电脑网卡2 的 IP**（C 能 ping 通的那个）；
- `CURRENT_YEAR` 改成当前年份（跨年时需同步改 `data\config.json` 里的年份）；
- 宿主端口 `8081` 如被占用可改。

## 5. 启动

```bash
cd D:\approval-slip
docker compose up -d
```

验证：
```bash
docker logs approval-h2cache    # 看到“开始同步/写入 N 行”
docker logs approval-query      # 看到“已加载数据库 … (N 条记录)”
```
浏览器访问 `http://C电脑IP:8081/`。

## 说明

- 镜像内已包含查询系统本体、JRE 8、H2 驱动和同步工具，C 电脑**不需要联网**。
- `h2cache` 容器每 15 分钟通过 B:9092 从 A 拉取**当年**库写入 `data\doc-YYYY.mv.db`；A/B 关机时同步失败但缓存保留。
- 往年库是静态本地文件，程序以只读方式打开，不参与同步。
- B 上转发器的“允许的客户端IP(C)”要填 **C 电脑的 IP**。
- 目录 `data` 必须对容器可写。
