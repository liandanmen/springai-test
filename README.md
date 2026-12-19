# 星河知识库 · 文档问答系统

基于 **Spring AI + pgvector** 的智能文档问答系统：上传文档 → 切分向量化 → 语义检索 → 大模型作答，**每条答案都附带原文引用**。

配套前端：[springai-test-frontend](https://github.com/liandanmen/springai-test-frontend)

除文档问答外，还包含 AI 流式对话与「海龟汤」推理游戏两个模块，用来验证同一套大模型接入、会话记忆与流式输出能力。

---

## 功能

| 模块 | 能力 |
|---|---|
| 文档问答 | txt / md / pdf / docx 上传解析、语义分块、向量检索、带引用的答案生成、SSE 流式输出 |
| 知识库管理 | 文档列表（分块数 / 字符数 / 索引状态）、删除时同步清理向量 |
| 敏感词过滤 | 入库前块级扫描，支持 **BLOCK（整块丢弃）/ MASK（打码）/ REVIEW（放行记日志）** 三级策略 |
| AI 对话 | 多会话管理、上下文记忆、流式输出 |
| 海龟汤 | 出题、多轮提问、AI 判定"是/否/无关"、揭底与历史局 |
| 账号安全 | BCrypt 密码、JWT 轮换（带宽限期）、CORS 白名单 |
| 成本防护 | 按接口分级的滑动窗口限流 + 全局日配额 |

---

## 技术栈

| 层次 | 选型 |
|---|---|
| 语言 / 框架 | Java 21、Spring Boot 4.1.1、Spring AI 2.1.0 |
| 数据访问 | MyBatis-Plus 3.5.15、Flyway（V1–V6 迁移） |
| 业务库 | MySQL 8.4 |
| 缓存 / 限流 | Redis 7 + Redisson + Lua 脚本 |
| 向量库 | PostgreSQL 17 + pgvector（HNSW，余弦距离，`vector(1024)`） |
| 大模型 | 阿里百炼 `qwen3.8-flash`（对话）、`text-embedding-v4`（向量化，1024 维）；可切换 DeepSeek |
| 鉴权 | JWT（jjwt 0.13）+ Spring Security Crypto（BCrypt） |
| 部署 | Docker Compose（5 容器）+ Nginx 反向代理 |

---

## 架构

```mermaid
flowchart LR
    U[浏览器] -->|:8080| N[Nginx]
    N -->|静态资源| S[Vue 3 前端]
    N -->|/api/**, /login| A[Spring Boot 应用]

    A -->|业务数据| M[(MySQL)]
    A -->|会话 / 限流| R[(Redis)]
    A -->|向量读写| P[(pgvector)]
    A -->|Embedding / Chat| L[百炼 · DeepSeek]
```

**双数据源**：MySQL 是 `@Primary` 业务库；PostgreSQL 单独配为 `vectorDataSource`，只给 `PgVectorStore` 用，两者不共享事务。

### 一次上传发生了什么

```mermaid
sequenceDiagram
    participant C as 浏览器
    participant A as 应用
    participant M as MySQL
    participant L as 百炼
    participant P as pgvector

    C->>A: POST /api/kb/upload
    A->>A: 清洗 → 按 300 token 分块 → 敏感词扫描
    A->>M: 事务开始：写入 kb_document + kb_chunk
    A->>L: 批量 embedding（一次请求）
    L-->>A: 1024 维向量
    A->>P: 写入 vector_store（uuid 主键）
    alt 向量化失败
        A->>P: 补偿删除残留向量
        A->>M: 事务回滚（不留幽灵文档）
        A-->>C: 文档向量化失败，请稍后重试
    else 成功
        A->>M: 状态更新为 INDEXED，提交
        A-->>C: documentId / chunkCount
    end
```

### 一次问答发生了什么

1. 问题向量化 → `similaritySearch(topK=5, threshold=0.30, filter=userId)`
2. 按分数降序编号 `[1] [2] [3]`，与提示词里的资料块严格对应
3. 低于阈值直接返回"未找到相关内容"，**不调用大模型**（省钱）
4. 答案携带引用来源（文件名 + 第几段 + 相似度分数）

---

## 检索效果评测

评测脚本与数据见 [RAG_EVAL.md](RAG_EVAL.md)，15 个问题覆盖定义、数值、流程、否定、跨段。

| 指标 | 结果 |
|---|---|
| hit@1 | **93%**（14/15） |
| hit@3 | **100%** |
| 最低命中分数 | 0.309 |
| 相似度阈值 | 0.30 |
| 分块大小 | 300 token（对比 500 后 hit@1 显著更优） |

阈值 0.30 的由来：全部命中样本的最低分是 0.309，取 0.30 既能滤掉无关块，又不会误杀正确答案。

---

## 关键设计决策

| 问题 | 做法 | 为什么 |
|---|---|---|
| 分块 | 按语义边界切 300 token，相邻块重叠 50 | 评测对比后选的最优值；重叠避免答案被切断 |
| 向量主键 | `uuid`（由自增 id 派生，见 `VectorIds`） | pgvector 表主键是 uuid，且要能反查分块 |
| 检索阈值 | 0.30 + 未命中不调模型 | 直接省掉无意义的大模型调用 |
| 上传一致性 | `@Transactional` + 向量补偿删除 | MySQL 与 pgvector 无法共用一个本地事务，只能"回滚 + 补偿" |
| 限流 | 每用户滑动窗口 + 全局日配额，接口分级 | 各接口成本差一个数量级；全局层防止注册小号绕过 |
| token | 轮换 + 60 秒宽限期 | 严格单 token 会让并发请求互相把对方挤成 401 |
| 异常 | 业务 `WARN` / 系统 `ERROR` 带堆栈 / 404 返回真 404 | 日志分级，且不把内部细节返回给前端 |
| 缓存 | 会话列表 Redis 缓存，失败降级查库 | 缓存不能成为单点故障 |

---

## 快速开始

### 方式一：Docker Compose（推荐）

```bash
git clone <本仓库> springai-test
git clone <前端仓库> aifirst-test
cd springai-test
cp .env.prod.example .env
vim .env                       # 填 3 个数据库密码 + 2 个 API Key + JWT 密钥
docker compose -f docker-compose.prod.yml up -d --build
```

浏览器打开 `http://服务器IP:8080`。详细步骤与排错见 [DEPLOY.md](DEPLOY.md)。

想把 Demo 挂在公网给面试官点开就用，见 [PUBLIC_DEMO.md](PUBLIC_DEMO.md)（内网穿透 / 香港 VPS / 备案三种方案的成本与操作）。

### 方式二：本地开发

依赖：JDK 21、Maven 3.9+、MySQL 8、Redis、带 pgvector 的 PostgreSQL。

```bash
# 环境变量（IDEA 的 Run Configuration 里配，或用系统环境变量）
MYSQL_PASSWORD=...
REDIS_PASSWORD=...
PG_VECTOR_HOST=127.0.0.1
PG_VECTOR_PORT=5433
PG_VECTOR_PASSWORD=...
OPENAI_API_KEY=...             # 百炼
DEEPSEEK_API_KEY=...
JWT_USER_SECRET_KEY=...        # 至少 32 字符

mvn spring-boot:run            # 后端 8081
```

前端：

```bash
npm install
npm run dev                    # http://localhost:5173，代理到 8081
```

### 测试

```bash
mvn test                       # 52 个用例
```

---

## 接口一览

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/register` `/login` | 注册 / 登录，返回 JWT |
| POST | `/api/kb/upload` | 上传文档（multipart） |
| GET | `/api/kb/documents` | 文档列表 |
| DELETE | `/api/kb/document/{id}` | 删除文档（含向量） |
| POST | `/api/kb/search` | 只检索不生成，用于调参与排错 |
| POST | `/api/kb/ask` | 问答（一次性返回） |
| POST | `/api/kb/ask/stream` | 问答（SSE 流式） |
| GET | `/api/kb/qa-records?limit=20` | 当前用户的文档问答历史（按时间倒序） |
| POST | `/api/ai/chat` | AI 对话 |
| POST | `/api/soup/*` | 海龟汤出题 / 提问 / 揭底 / 历史 |
| GET | `/api/admin/users` | 管理员：查看全部用户（含 role/status/时间） |
| POST | `/api/admin/users` | 管理员：创建用户 `{username,password,role}` |
| PUT | `/api/admin/users/{id}` | 管理员：改 `role` / `status` / `password` |
| DELETE | `/api/admin/users/{id}` | 管理员：删除用户 |

统一响应体：`{"code":1|0, "data":..., "msg":...}`。

### 文档问答历史（V8）

`V8__kb_qa_record.sql` 新建 `kb_qa_record` 表，记录每次文档问答（`/api/kb/ask` 和 `/api/kb/ask/stream` 都写）：

| 列 | 说明 |
|---|---|
| id | 自增主键 |
| user_id | 提问用户（按用户隔离，带 `(user_id, created_at)` 和 `(user_id, id)` 索引） |
| question / answer | 问题与回答正文 |
| found | 是否引用到文档依据（1 有 / 0 无） |
| source_count | 引用来源数量 |
| source_json | 引用来源快照 JSON（index/documentId/fileName/chunkIndex/score，不含正文） |
| elapsed_ms | 问答耗时（毫秒） |
| created_at | 提问时间，默认当前时间 |

- 写入失败只打 WARN 日志，不影响问答本身返回。
- 未召回到任何文档的提问也会记录（found=0，answer 为固定提示）。
- 历史查询：`GET /api/kb/qa-records?limit=20`（limit 1~100，默认 20，按 id 倒序）。
- 流式回答在 `doOnComplete` 时把累积的 answer 写入，成功/失败引用判断与一次性问答一致。

### 用户管理（课程要求）

- `app_user` 表在 V7 迁移中新增 `role`（USER / ADMIN）、`status`（ACTIVE / DISABLED）、`created_at`、`last_login_at`。
- 首次启动 `AdminBootstrap` 自动创建初始管理员：`admin / Admin@123456`（可用环境变量 `ADMIN_USERNAME` / `ADMIN_PASSWORD` 覆盖，上线请修改）。
- 管理员接口由 `AdminUserInterceptor` 按数据库角色 + 状态实时校验；普通用户访问返回 403。
- 登录时若 `status=DISABLED` 返回「账号已被禁用，请联系管理员」；管理员不能禁用/降级/删除当前登录账号。
- 安卓原生客户端：`D:\codeidea\xinghe-android`（Java + XML，登录注册 + 知识库 + 用户管理）。

### 限流额度

| 接口 | 限制 | 可配置项 |
|---|---|---|
| `/api/kb/ask`、`/api/kb/ask/stream` | 10 次/分 | `RATE_LIMIT_ASK_PER_MINUTE` |
| `/api/kb/search`、`/api/kb/index` | 30 次/分 | `RATE_LIMIT_SEARCH_PER_MINUTE` |
| `/api/kb/upload` | 5 次/10 分 | `RATE_LIMIT_UPLOAD_PER_TEN_MINUTES` |
| 全局 | 300 次/天 | `RATE_LIMIT_GLOBAL_DAILY_LLM_CALLS` |

超限返回 `429` + `Retry-After` 响应头；Redis 不可用时 **fail-closed**（拒绝请求），不会变成"限流失效"。

---

## 项目结构

```
src/main/java/org/example/springaitest/
├── config/         # 双数据源、CORS、ChatClient、PgVectorStore
├── controller/     # 用户、知识库、AI 对话、海龟汤
├── service/        # 业务实现（索引、检索、问答、限流、敏感词）
├── handler/        # JWT 鉴权、限流、全局异常
├── properties/     # 类型安全的配置绑定
├── mapper/ pojo/   # MyBatis-Plus
└── utils/          # 分块、向量 id、JWT

src/main/resources/
├── db/migration/   # Flyway V1–V6
└── *.lua           # 限流、token 轮换脚本
```

演示数据重置：`bash deploy/reset-demo.sh`（默认账号 `demo` / `demo12345`）。

---

## 相关文档

| 文档 | 内容 |
|---|---|
| [DEPLOY.md](DEPLOY.md) | 云服务器部署、排障对照表、静态 IP 配置 |
| [PUBLIC_DEMO.md](PUBLIC_DEMO.md) | 公网展示方案（内网穿透 / 海外 VPS / 备案）与安全清单 |
| [RAG_EVAL.md](RAG_EVAL.md) | 分块、topK、阈值的评测过程与结论 |
| [VECTOR_STORE_MIGRATION.md](VECTOR_STORE_MIGRATION.md) | 从内存索引迁移到 pgvector 的全过程与踩坑 |
| [INTERVIEW.md](INTERVIEW.md) | 项目讲述手册（面向面试的追问预案） |
| [STUDY_PLAN.md](STUDY_PLAN.md) | 复盘与学习清单（踩坑根因、知识盲区、自测题） |

---

## 已知取舍

- **上传事务包住了 embedding 调用**：并发上传会占用数据库连接。生产级做法是状态机（`PENDING → INDEXED/FAILED`）+ 异步清理任务，本项目为可读性选择了更简单的事务回滚。
- **向量库与业务库不共享事务**：只能靠补偿删除保证"最终没有孤儿向量"，而不是强一致。
- **没有做多知识库隔离**：当前按 `userId` 隔离，多知识库需要一个 `kb_id` 维度的改造。
- **敏感词表存在数据库**：规模大了要换 Aho-Corasick 或 DFA 实现。

---

## 许可

学习与作品展示用途。