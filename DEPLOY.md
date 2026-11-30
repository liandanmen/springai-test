# 部署到云服务器（2 核 4G）

目标：一条命令起整套服务，浏览器打开 `http://服务器IP:8080` 就能用。

## 0. 目录结构

前后端两个仓库放在**同一级目录**下，因为编排文件用 `../aifirst-test` 作为前端构建上下文：

```
/opt/app/
├── springai-test/          # 后端仓库（含 Dockerfile、docker-compose.prod.yml）
│   ├── .env                # 从 .env.prod.example 复制，不提交 Git
│   └── ...
└── aifirst-test/           # 前端仓库（含 Dockerfile、deploy/nginx.conf）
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
vim .env                    # 填 3 个密码 + 2 个 API Key + JWT 密钥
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
| 前端能打开但接口 502 | `app` 还没起来，`docker logs kb-app` 看；或后端端口不是 8081 |
| 聊天不流式，要等很久才一次性出来 | Nginx 少了 `proxy_buffering off`（本仓库的 `deploy/nginx.conf` 已包含） |
| 上传报 413 | `client_max_body_size` 和后端 `max-file-size` 没对齐 |
| 构建时被 OOM 杀掉 | 没加 swap，或 Maven 并发太高 |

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
- [ ] 演示账号限流：`AiChatRateLimiter` 把额度和日总量调小，防止别人刷爆 API Key
- [ ] 每天定时重置演示数据，避免演示库被传满垃圾文件
- [ ] 云服务器安全组只放 22 / 8080（或 80/443）