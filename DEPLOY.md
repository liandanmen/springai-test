# 部署到云服务器（2 核 4G）

目标：一条命令起整套服务，浏览器打开 `http://服务器IP:8080` 就能用。

> 需要把服务暴露到公网（HTTPS、域名、内网穿透）时，见 [PUBLIC_DEMO.md](PUBLIC_DEMO.md)。

## 0. 目录结构

前后端两个仓库放在**同一级目录**下，因为编排文件用 `../aifirst-test` 作为前端构建上下文：

```
/opt/app/
├── springai-test/          # 后端仓库（含 Dockerfile、docker-compose.prod.yml）
│   ├── .env                # 从 .env.prod.example 复制，不提交 Git
│   └── ...
└── aifirst-test/           # 前端仓库（含 Dockerfile、deploy/nginx.conf）
```

前端目录名可以不同（比如服务器上叫 `aifirst-webtest`），只要在 `.env` 里覆盖：

```bash
FRONTEND_DIR=../aifirst-webtest
```

## 1. 服务器准备

```bash
# 安装 Docker（Ubuntu 22.04）
curl -fsSL https://get.docker.com | sh
sudo usermod -aG docker $USER   # 重新登录后生效，之后不用 sudo

# 2G 内存的机器建议加 2G swap，否则 Maven 构建阶段容易被 OOM 杀掉
sudo fallocate -l 2G /swapfile && sudo chmod 600 /swapfile
sudo mkswap /swapfile && sudo swapon /swapfile
echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab
```

## 2. 拉代码 + 配置

```bash
cd /opt/app
git clone <你的后端仓库> springai-test
git clone <你的前端仓库> aifirst-test

cd springai-test
cp .env.prod.example .env
vim .env                    # 填 3 个数据库密码 + 2 个 API Key + JWT 密钥 + 访问地址
```

`.env` 里三个容易漏的配置：

```bash
# 浏览器访问的地址，必须和实际访问的 Origin 完全一致（含协议和端口）
# 填错的后果：浏览器发 POST 被 CORS 拒绝，表现为「登录报 403」
CORS_ALLOWED_ORIGINS=http://192.168.88.50:8080

# 限流，公网 demo 必须设，否则别人注册小号就能刷爆百炼额度
RATE_LIMIT_GLOBAL_DAILY_LLM_CALLS=300
RATE_LIMIT_ASK_PER_MINUTE=10

# 前端目录名和后端不在同一级时改这里
FRONTEND_DIR=../aifirst-test
```

`JWT` 密钥至少 32 个字符，不够长应用会启动失败（`JwtProperties` 里有校验）：

```bash
openssl rand -base64 32
```

## 3. 启动

```bash
cd /opt/app/springai-test
docker compose -f docker-compose.prod.yml up -d --build
```

首次构建约 5~10 分钟（要下载 Maven 依赖和 npm 包）。之后改代码只需 `up -d --build app web`。

## 4. 验证

```bash
# 5 个容器都该是 Up / healthy
docker compose -f docker-compose.prod.yml ps

# 后端启动日志：看到 Flyway 迁移 + Tomcat 8081 就好
docker logs -f kb-app

# MySQL 里表建出来了吗（全新库应该自动跑完 V1~V6，共 9 张表）
docker exec kb-mysql mysql -uroot -p"$MYSQL_PASSWORD" -e "use springai; show tables;"

# 向量库的 vector_store 表建出来了吗
docker exec kb-pgvector psql -U postgres -d springai_vectors -c "\dt"
```

浏览器打开 `http://服务器IP:8080`，注册账号 → 上传文档 → 提问。

灌入演示数据（建 `demo` 账号 + 3 篇示例文档）：

```bash
cd /opt/app/springai-test
bash deploy/reset-demo.sh
```

验证 CORS 白名单是否配对（必须是 200，不是 403）：

```bash
curl -s -o /dev/null -w '%{http_code}\n' -X POST http://服务器IP:8080/login \
  -H 'Origin: http://服务器IP:8080' -H 'Content-Type: application/json' \
  -d '{"username":"x","password":"y"}'
```

验证限流是否生效（连发 6 次上传，第 6 次应该是 429）：

```bash
curl -s -D - -o /dev/null -X POST http://服务器IP:8080/api/kb/upload \
  -H "Authorization: Bearer $TOKEN" -F "file=@/tmp/x.txt" | grep -i retry-after
```

## 5. 内存占用参考（2C4G）

| 服务 | 约占用 |
|---|---|
| MySQL | 500 MB |
| 后端 JVM | 700 MB |
| PostgreSQL | 300 MB |
| Redis | 180 MB |
| Nginx | 20 MB |
| **合计** | **约 1.7 GB**，剩余留给系统和构建 |

用 `docker stats --no-stream` 看实际值。如果内存吃紧，先降 `JAVA_TOOL_OPTIONS` 里的 `-Xmx`。

## 6. 常见问题

| 现象 | 原因 / 处理 |
|---|---|
| `app` 反复重启，日志报 `Access denied for user 'root'` | `MYSQL_PASSWORD` 和 mysql 容器初始化时用的不一致。**改密码后要 `docker compose down -v` 重建数据卷** |
| 报 `springai.jwt.user-secret-key 必须至少为 32 个 UTF-8 字节` | `.env` 里的 `JWT_USER_SECRET_KEY` 太短 |
| 报 `relation "vector_store" does not exist` | pgvector 的自动建表没生效，手动建（见下） |
| 前端能打开但接口 502 | `app` 还没起来（`docker logs kb-app`）；**或重建过 app 但没重启 web**——nginx 会缓存后端容器 IP，编排文件里已用 `resolver 127.0.0.11 valid=10s` + 变量形式的 `proxy_pass` 解决，若仍有问题 `docker restart kb-web` |
| 登录报 403 `Invalid CORS request` | `.env` 的 `CORS_ALLOWED_ORIGINS` 和浏览器地址不一致（协议、端口都要对），改完 `docker compose up -d app` |
| 聊天不流式，要等很久才一次性出来 | Nginx 少了 `proxy_buffering off`（本仓库的 `deploy/nginx.conf` 已包含） |
| 上传报 413 | `client_max_body_size` 和后端 `max-file-size` 没对齐 |
| 构建时被 OOM 杀掉 | 没加 swap，或 Maven 并发太高 |
| 接口突然连不上，IP 也变了 | 虚拟机用 DHCP 时租约变化会换地址。配静态 IP（Ubuntu + NetworkManager 的 netplan 示例见下） |

手动建向量表（自动建表失效时）：

```sql
CREATE EXTENSION IF NOT EXISTS vector;
CREATE TABLE IF NOT EXISTS public.vector_store (
    id        uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    content   text,
    metadata  json,
    embedding vector(1024)
);
CREATE INDEX IF NOT EXISTS vector_store_embedding_idx
    ON public.vector_store USING hnsw (embedding vector_cosine_ops);
```

## 7. 上线前必做（安全 + 成本）

- [ ] `.env` 不要提交 Git（已在 `.gitignore` 里）
- [ ] MySQL / Redis / PostgreSQL **不要**映射到宿主机端口（编排文件里已经注释掉）
- [ ] `CORS_ALLOWED_ORIGINS` 填成真实访问地址，**不要用 `*`**
- [ ] 限流默认值够用吗：`RateLimitProperties` 的 `ask-per-minute`（默认 10）、
      `global-daily-llm-calls`（默认 300）。公网 demo 建议把日总量压到 100~300
- [ ] 生产关闭接口文档：编排文件已设 `SPRINGDOC_API_DOCS_ENABLED=false`
- [ ] 定时重置演示库：`crash`/`cron` 里跑 `bash deploy/reset-demo.sh`，避免被传满垃圾文件
- [ ] 云服务器安全组只放 22 / 8080（或 80/443）

### 配静态 IP（避免重启后地址变化）

```bash
# 备份
mkdir -p /root/netplan-backup && cp -a /etc/netplan/*.yaml /root/netplan-backup/

cat > /etc/netplan/00-static-ip.yaml <<'EOF'
network:
  version: 2
  renderer: NetworkManager
  ethernets:
    ens33:
      dhcp4: false
      dhcp6: false
      addresses:
        - 192.168.88.50/24
      routes:
        - to: default
          via: 192.168.88.2
      nameservers:
        addresses: [223.5.5.5, 114.114.114.114]
EOF

rm -f /etc/netplan/00-installer-config.yaml /etc/netplan/01-netcfg.yaml /etc/netplan/01-network-manager-all.yaml
chmod 600 /etc/netplan/00-static-ip.yaml
netplan apply
```

改完记得同步 `.env` 里的 `CORS_ALLOWED_ORIGINS`。