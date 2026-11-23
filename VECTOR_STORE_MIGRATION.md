# 从内存索引迁移到真实向量库（pgvector）

> 目标：把 `SimpleVectorStore`（内存 Map + 暴力扫描 + JSON 落盘）替换为 PostgreSQL + pgvector（HNSW 索引）。
>
> 本文档面向当前项目 `springai-test` 的实际状态编写，**不是通用教程**。每一步都有"验证点"，做完一步验一步，出问题能立刻定位。

---

## 0. 先确认三件事

### 0.1 Docker 在哪台机器上

这决定了 JDBC 的 host 怎么写，先搞清楚再往下走：

| 情况 | JDBC host | 说明 |
|---|---|---|
| Docker Desktop + WSL2，和应用同一台 Windows | `localhost` | WSL2 会把容器端口映射到 Windows 的 localhost |
| 独立的 Linux 机器 / 虚拟机（**本项目属于这种**）| **那台机器的 IP**，如 `192.168.1.50` | 要检查防火墙 + PG 的 `listen_addresses` |

在 Linux 上先跑一下确认 Docker 正常，同时**看端口有没有被占用**：

```bash
docker --version

# 关键：看 5432 是不是已经被别的容器占了
docker ps --format 'table {{.Names}}\t{{.Image}}\t{{.Ports}}'
```

> **本项目实测**：这台 VM 上已有 `reactive_resume-postgres-1`（`postgres:latest`，占用 `0.0.0.0:5432`）。
> 那是**另一个项目的数据库，不要动它**。本项目的 pgvector 改用宿主机 **5433** 端口。

### 0.2 拿到虚拟机的 IP

在 **Linux 上**执行：

```bash
hostname -I
# 或者
ip -4 addr show | grep inet
```

记下形如 `192.168.x.x` 的那个地址，本文档后面统一写作 `<VM_IP>`。

### 0.3 连通性自检（重要，别跳过）

在 **Windows 上**（PowerShell）验证端口通不通，**不是**在 Linux 上 `psql` 成功就以为通了：

```powershell
Test-NetConnection -ComputerName <VM_IP> -Port 5433
```

`TcpTestSucceeded : True` 才能进下一步。

连不通按顺序查：

1. 容器是否真的起来了：`docker ps` 里 PORTS 那列有 `0.0.0.0:5433->5432/tcp`
2. 虚拟机防火墙：`sudo ufw status` → 需要放行 `5433`
3. VMware 网络模式：NAT / 桥接都能从 Windows 访问，但**仅主机（Host-Only）**模式下 Windows 不一定能路由到
4. IP 是不是变了（VM 重启后 DHCP 可能换 IP）

### 0.4 记下两个关键事实（已验证，别猜）

| 事实 | 值 | 影响到 |
|---|---|---|
| embedding 维度 | **1024** | pgvector 表的 `vector(1024)` 是 DDL，写错就插不进去 |
| `kb_chunk.vector_id` 现有值 | `"2"`、`"27"` 这类**数字串** | pgvector 主键是 `uuid` 类型，**直接插会报错**，必须先转换（第 6 节）|

---

## 1. 起 pgvector 容器

### 方式 A：docker run（最快）

```bash
docker run -d \
  --name pgvector-kb \
  -p 5433:5432 \
  -e POSTGRES_USER=postgres \
  -e POSTGRES_PASSWORD='换成你自己的密码' \
  -e POSTGRES_DB=springai_vectors \
  -v pgvector_data:/var/lib/postgresql/data \
  --restart unless-stopped \
  pgvector/pgvector:pg17
```

参数逐个说：

- `-p 5433:5432`：**宿主机 5433 → 容器内 5432**。宿主机 5432 已被另一个项目的 postgres 占用，所以对外用 5433。容器内永远是 5432，不用改。
- `-v pgvector_data:...`：命名卷。**不加这句，容器一删向量全没了。**
- `--restart unless-stopped`：机器重启后容器自动起，不然你第二天连不上会怀疑人生。
- 镜像必须是 **`pgvector/pgvector`**，不是 `postgres`。官方 `postgres` 镜像**不带 vector 扩展**，`CREATE EXTENSION vector` 会直接失败。

### 方式 B：docker compose（推荐，可进仓库）

在项目里建 `docker/vector-db.yml`：

```yaml
services:
  pgvector:
    image: pgvector/pgvector:pg17
    container_name: pgvector-kb
    ports:
      - "5433:5432"          # 宿主机 5433，避开已占用的 5432
    environment:
      POSTGRES_USER: postgres
      POSTGRES_PASSWORD: ${PG_VECTOR_PASSWORD}
      POSTGRES_DB: springai_vectors
    volumes:
      - pgvector_data:/var/lib/postgresql/data
    restart: unless-stopped

volumes:
  pgvector_data:
```

启动：`docker compose -f docker/vector-db.yml up -d`（`PG_VECTOR_PASSWORD` 从环境变量或 `.env` 读，**不要把密码写进 yml 提交到 Git**）。

### 验证容器 OK

```bash
docker ps --filter name=pgvector-kb
# PORTS 那列必须是 0.0.0.0:5433->5432/tcp

docker logs pgvector-kb | tail -20
# 看到 "database system is ready to accept connections" 才算起来

# 确认扩展可用（这一句能过，说明镜像对了）
docker exec -it pgvector-kb psql -U postgres -d springai_vectors -c "CREATE EXTENSION IF NOT EXISTS vector;"
docker exec -it pgvector-kb psql -U postgres -d springai_vectors -c "\dx"
# 列表里要有 vector
```

### 1.1 安全提醒（远端 Linux 必看）

虚拟机上的 `-p 5433:5432` 等于**把数据库暴露给整个局域网**。至少做其中一个：

```bash
# 只放行你自己的 Windows IP
sudo ufw allow from <你的Windows_IP> to any port 5433
```

`<你的Windows_IP>` 在 Windows 上用 `ipconfig` 看（和 VM 同网段那个）。

---

## 2. 为什么**不要**用 `spring-ai-starter-vector-store-pgvector`

官方文档给的是这个 starter，它假设 **PostgreSQL 就是你唯一的数据源**，会去读 `spring.datasource.*` 自动装配。

**但你的 `spring.datasource` 是 MySQL**（`DatabaseConfiguration` 里那个 `@Primary businessDataSource`）。直接用 starter 会有两个后果：

1. `PgVectorStore` 拿着 MySQL 的 DataSource 去连，启动即失败；
2. 就算侥幸启动，也会和 MyBatis 抢同一个 DataSource 配置。

**所以走"手动装配"路线**：用 `spring-ai-pgvector-store` 模块（非 starter），自己建一个**独立 DataSource** 指向 PG，只给向量库用。

```
MySQL  ──@Primary──> businessDataSource ──> MyBatis / Flyway / kb_chunk
PostgreSQL ────────> vectorDataSource   ──> PgVectorStore（只有它用）
```

---

## 3. 加依赖

`pom.xml`：

```xml
<!-- pgvector 实现（不是 starter！） -->
<dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-pgvector-store</artifactId>
</dependency>

<!-- PostgreSQL 驱动 -->
<dependency>
    <groupId>org.postgresql</groupId>
    <artifactId>postgresql</artifactId>
    <scope>runtime</scope>
</dependency>
```

版本由已有的 `spring-ai-bom` 管，**不要写 version**。

> ⚠️ 你一直用 `mvn -o` 离线构建。这两个 jar 本地仓库里没有，**必须先联网解析一次**：
>
> ```powershell
> mvn dependency:resolve
> ```
>
> 成功之后再切回 `mvn -o compile`。

**验证点**：

```powershell
mvn -o dependency:tree | Select-String pgvector
# 应该能看到 org.springframework.ai:spring-ai-pgvector-store
```

---

## 4. 配置

### 4.1 `application.yaml` 追加

```yaml
spring:
  # 注意：spring.datasource 保持原样（MySQL），不要动！
  vector-datasource:
    # <VM_IP> 换成虚拟机 IP；端口是宿主机映射的 5433，不是 5432
    url: jdbc:postgresql://${PG_VECTOR_HOST:192.168.1.50}:${PG_VECTOR_PORT:5433}/springai_vectors
    username: postgres
    password: ${PG_VECTOR_PASSWORD:}
    driver-class-name: org.postgresql.Driver
    hikari:
      maximum-pool-size: 5
      connection-init-sql: SET hnsw.ef_search = 100   # 查询时的搜索宽度，召回/延迟旋钮
```

> 建议把 `<VM_IP>` 放进环境变量 `PG_VECTOR_HOST`（IDE 的 Run Configuration 里配），
> 因为虚拟机重启后 DHCP 可能换 IP，写死在 yaml 里迟早要改。**密码同理，不要提交。**

`hnsw.ef_search` 是 HNSW 的**在线**可调参数：

- 默认 40，偏小，追求低延迟
- 调大 → 召回更高、更慢
- 调到 100 是常见折中；**换库后如果评测退化，第一个该动的就是它**

### 4.2 `DatabaseConfiguration.java` 加第二个数据源

保持原有 `@Primary` 业务数据源不动，**追加**：

```java
@Bean
@ConfigurationProperties("spring.vector-datasource")
public DataSourceProperties vectorDataSourceProperties() {
    return new DataSourceProperties();
}

@Bean
public DataSource vectorDataSource(
        @Qualifier("vectorDataSourceProperties") DataSourceProperties properties) {
    return properties.initializeDataSourceBuilder().build();
}
```

> **千万别把 `JdbcTemplate` 也注册成 Bean。** Spring Boot 的 `JdbcTemplateAutoConfiguration` 是 `@ConditionalOnMissingBean`，一旦容器里有一个 `JdbcTemplate`，自动配置就整体退让——其他依赖 `JdbcTemplate` 的组件（比如 chat-memory-jdbc）会拿到你这个 PG 的，等于连错库。
>
> 正确做法：在 `vectorStore()` 方法**内部** `new JdbcTemplate(dataSource)`，用完就扔，不暴露成 Bean。

---

## 5. 换掉 `OpsVectorStoreConfig`

### 5.1 删除旧文件

```powershell
git rm src/main/java/org/example/springaitest/config/OpsVectorStoreConfig.java
```

那 99 行全部作废：落盘、加载、重建逻辑，真库自己管。

### 5.2 新建 `config/PgVectorStoreConfig.java`

```java
package org.example.springaitest.config;

import javax.sql.DataSource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.pgvector.PgVectorStore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 真实向量库装配：PostgreSQL + pgvector（HNSW 索引）。
 *
 * <p>为什么不用官方 starter：starter 会复用 spring.datasource，而本项目的主数据源是
 * MySQL。这里给向量库单独一个 DataSource，两条链路彻底隔离。
 */
@Slf4j
@Configuration
public class PgVectorStoreConfig {

    @Bean
    public VectorStore vectorStore(@Qualifier("vectorDataSource") DataSource vectorDataSource,
                                   EmbeddingModel embeddingModel) {
        // 刻意不注册成 Bean，避免影响 JdbcTemplate 的自动配置
        JdbcTemplate jdbc = new JdbcTemplate(vectorDataSource);

        VectorStore store = PgVectorStore.builder(jdbc, embeddingModel)
                .dimensions(1024)                                      // 写死，和表结构一致
                .distanceType(PgVectorStore.PgDistanceType.COSINE_DISTANCE)
                .indexType(PgVectorStore.PgIndexType.HNSW)
                .initializeSchema(true)                                // 自动建表 + 建索引
                .vectorTableName("vector_store")
                .maxDocumentBatchSize(10000)
                .build();

        log.info("pgvector 向量库已装配：table=vector_store dimensions=1024 index=HNSW distance=COSINE");
        return store;
    }
}
```

> 枚举类名以 IDE 补全为准：`PgVectorStore.PgDistanceType` / `PgVectorStore.PgIndexType`。
> 如果 2.0.1 里改成了静态导入的形式（`import static ...PgDistanceType.COSINE_DISTANCE`），按 IDE 提示写即可。

### 5.3 改 service 里注入的类型

`DocumentIndexServiceImpl.java` 第 40 行：

```java
// 改前
private final SimpleVectorStore vectorStore;
// 改后
private final VectorStore vectorStore;      // org.springframework.ai.vectorstore.VectorStore
```

删掉 `import ...SimpleVectorStore;`。

### 5.4 删掉落盘相关代码

| 位置 | 动作 |
|---|---|
| `persistIndex()` 方法（约 20 行）| 整个删除 |
| 第 143 行附近 `if ("INDEXED".equals(...)) persistIndex();` | 删除 |
| `delete()` 里 `if (!vectorIds.isEmpty()) persistIndex();` | 删除 |
| `KbProperties` 的 `indexFile`、`rebuildOnStart` 字段 | 删除 |
| `application.yaml` 的 `springai.kb.index-file`、`rebuild-on-start` | 删除 |
| `.gitignore` 的 `data/` | 可删（不再产生索引文件）|

### 5.5 保留的部分（不要动）

- `vectorStore.add(vectorDocs)` —— 接口方法，签名不变
- `vectorStore.delete(vectorIds)` —— 同上
- `SearchRequest` 的 `topK` / `similarityThreshold` / `filterExpression` —— 都是通用抽象

**这就是 Spring AI 抽象层的价值：业务代码几乎不用改，只换装配。**

---

## 6. 关键坑：`vector_id` 不是 UUID

### 为什么必须处理

pgvector 的建表语句（Spring AI 版）：

```sql
CREATE TABLE vector_store (
    id uuid DEFAULT uuid_generate_v4() PRIMARY KEY,
    content text,
    metadata json,
    embedding vector(1024)
);
```

`id` 是 **uuid 类型**。你现在传的 `"27"` 会直接报：

```
ERROR: invalid input syntax for type uuid: "27"
```

### 解决方案：把数字 id 确定性地映射成 UUID

不改业务逻辑，只做一次数据迁移。用"名字 UUID"保证同一个 chunk 永远得到同一个 UUID：

```java
UUID id = UUID.nameUUIDFromBytes(("kb-chunk:" + chunkId).getBytes(StandardCharsets.UTF_8));
```

这样：

- 幂等：重复跑结果一样
- 可推导：不需要额外存映射表
- `delete(ids)` 依然能对得上号

### 一次性回填 Runner

新建 `src/main/java/org/example/springaitest/tools/VectorBackfillRunner.java`：

```java
package org.example.springaitest.tools;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.springaitest.mapper.KbChunkMapper;
import org.example.springaitest.pojo.KbChunk;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 一次性迁移：把 kb_chunk 里的块重新写入 pgvector，并回写 UUID 到 vector_id。
 *
 * <p>用 upsert 而不是 add，因为 upsert 相同 id 会覆盖，可以放心重复执行。
 * <p>只在显式开启开关时运行：--app.vector-backfill=true
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "app.vector-backfill", havingValue = "true")
public class VectorBackfillRunner implements ApplicationRunner {

    private final KbChunkMapper chunkMapper;
    private final VectorStore vectorStore;
    private final EmbeddingModel embeddingModel;

    @Override
    public void run(ApplicationArguments args) {
        List<KbChunk> chunks = chunkMapper.selectList(Wrappers.<KbChunk>lambdaQuery());
        log.warn("开始回填向量库，共 {} 个块", chunks.size());

        int ok = 0;
        for (KbChunk c : chunks) {
            UUID uuid = UUID.nameUUIDFromBytes(("kb-chunk:" + c.getId()).getBytes(StandardCharsets.UTF_8));

            Document doc = new Document(uuid.toString(), c.getContent(), Map.of(
                    "userId", String.valueOf(c.getUserId()),
                    "documentId", String.valueOf(c.getDocumentId()),
                    "chunkIndex", c.getChunkIndex()));

            float[] vector = embeddingModel.embed(c.getContent());
            vectorStore.upsert(List.of(new org.springframework.ai.document.EmbeddedDocument(doc, vector)));

            c.setVectorId(uuid.toString());
            chunkMapper.updateById(c);
            ok++;
        }
        log.warn("回填完成：{} 个块已写入 pgvector 并回写 vector_id", ok);
    }
}
```

运行一次：

```powershell
mvn spring-boot:run "-Dspring-boot.run.arguments=--app.vector-backfill=true"
```

> 你的数据只有 7 个块，这一步只花 7 次 embedding 调用，几秒钟。
>
> **如果嫌麻烦**：也可以直接把这 4 篇文档删掉重新上传一遍，效果一样——但要记得先 `TRUNCATE vector_store`。

**验证点**：

```bash
docker exec -it pgvector-kb psql -U postgres -d springai_vectors -c \
  "SELECT count(*) FROM vector_store; SELECT id, metadata FROM vector_store LIMIT 3;"
```

条数应该等于 `kb_chunk` 的行数（7）。

---

## 7. 启动验证（4 个 Gate）

### Gate 1：表结构正确

```bash
docker exec -it pgvector-kb psql -U postgres -d springai_vectors -c "\d vector_store"
```

必须看到：

- `embedding | vector(1024)`
- 索引：`... USING hnsw (embedding vector_cosine_ops)`

索引没建出来最常见的原因是 `initializeSchema(false)`（Spring AI **默认就是 false**，这是 2.x 的 breaking change）。

### Gate 2：启动日志

```
pgvector 向量库已装配：table=vector_store dimensions=1024 index=HNSW distance=COSINE
```

并且 **不应该**再出现 `Calling EmbeddingModel for document id = ...`（启动零 embedding 调用，因为真库自己持久化）。

### Gate 3：接口验证

```powershell
# 检索
$r = Invoke-RestMethod -Uri 'http://localhost:8081/api/kb/search' -Method Post `
     -Headers @{Authorization="Bearer $token";'Content-Type'='application/json'} `
     -Body (@{question='差旅费报销需要哪些材料'} | ConvertTo-Json)
$r.data | Select-Object score, fileName, chunkIndex
```

期望：分数的量级和迁移前接近（0.4~0.7），不是 0 也不是 0.99。

### Gate 4：多租户隔离

用**另一个账号**（名下没有文档）检索同一个问题，必须返回 0 条。

这是最容易出问题的地方：如果 PG 里的过滤没生效，会返回**别人**的文档——这是安全事故，不是 bug。

```sql
-- 顺手确认元数据确实存进去了，且 userId 是字符串
SELECT metadata->>'userId' AS uid, count(*) FROM vector_store GROUP BY 1;
```

> 注意：`filterExpression("userId == '1'")` 里 `'1'` 是**字符串**。PG 里 `metadata->>'userId'` 返回 text，比较成立。**如果哪天你在 metadata 里写数字而不是字符串，这里会静默失配**（返回空），不会报错。这就是"静默失败"的坑。

---

## 8. 重跑评测（这一步不能省）

HNSW 是**近似**检索，召回率不再是 100%。**换库必须用同一套评测回归。**

```powershell
$env:OPENAI_API_KEY='...'
mvn -o test "-Dtest=RagRetrievalEvalTests"
```

### 验收标准

| 指标 | 迁移前（内存实现，精确检索）| 迁移后（pgvector HNSW）| 判定 |
|---|---|---|---|
| hit@1 | 93% | ≥ 90% | 掉超过 3 个点要查 `ef_search` |
| hit@3 | 100% | 100% | 掉一条就要查 |
| 平均召回 | 3.3 | 3.0~3.4 | 明显下降说明阈值/距离度量不匹配 |
| 空召回 | 0 | 0 | 出现空召回说明阈值语义变了 |

**如果退化**，按顺序排查：

1. `hnsw.ef_search` 提到 200 再测
2. 确认距离度量：`COSINE_DISTANCE` 对应你原来的余弦相似度
3. 确认 `embedding` 维度真的是 1024（不是 1536 默认值）
4. 确认阈值换算：pgvector 存的是距离，Spring AI 转成相似度，`0.30` 的含义应该一致——但**验证方式是看分数分布**，不是看文档

### 把结果记进 `RAG_EVAL.md`

新增一节「向量库迁移对比」，这是面试时最有说服力的一段：**你不是"换了个库"，你是"用数据证明换库没有退化"**。

---

## 9. 回滚方案

动手前先开分支：

```powershell
git switch -c feature/pgvector
```

出问题：

```powershell
git switch main
docker rm -f pgvector-kb          # 容器删掉，数据卷保留
```

**MySQL 里的数据全程没有被改动**（除了 `vector_id` 回写），所以回滚成本很低。如果连 `vector_id` 也要退回原始数字串，删掉那 7 行的 UUID 值手工改回去即可。

---

## 10. 排错对照表

| 报错 | 原因 | 解法 |
|---|---|---|
| `port is already allocated` / `Bind for 0.0.0.0:5432 failed` | 宿主机 5432 被占（本项目已有另一个 postgres） | 对外映射改用 `-p 5433:5432` |
| `extension "vector" is not available` | 用了 `postgres` 镜像而不是 `pgvector/pgvector` | 换镜像 `pgvector/pgvector:pg17` |
| `invalid input syntax for type uuid: "27"` | vector_id 还是数字串 | 走第 6 节回填 |
| `expected 1024 dimensions, not 1536` | `dimensions` 没配，用了默认 1536 | builder 里 `.dimensions(1024)` |
| `type "vector" does not exist` | 扩展没装 / `initializeSchema` 为 false | 设 true；或手工 `CREATE EXTENSION vector;` |
| `relation "vector_store" does not exist` | 同上 | 同上 |
| `Connection refused` | 容器没起 / 端口没映射 / 防火墙 | `docker ps`；`Test-NetConnection` |
| 连不上且容器正常 | 连的是 `localhost` 而不是 `<VM_IP>` | 应用跑在 Windows，PG 在 VM，必须用 VM IP |
| `password authentication failed` | 密码不对，或连到了另一个 postgres（5432 那个）| 核对端口 5433 和密码 |
| `FATAL: no pg_hba.conf entry` | 远端 PG 不认这个来源 IP | 官方镜像设了 `POSTGRES_PASSWORD` 时默认允许远程，通常不会遇到 |
| 检索返回 0 条但数据在 | 过滤条件类型不匹配 / 阈值太高 | 先去掉 `filterExpression` 测，再逐项加回 |
| 第一次查询很慢（秒级）| 索引没生效，走了顺序扫描 | `EXPLAIN` 看是否用 `vector_store_embedding_idx` |
| 启动时报两个 DataSource 冲突 | 第二个 DS 没有 `@Qualifier` | 显式按名字注入 |

---

## 11. 官方文档看哪几页

| 要查的东西 | 地址 |
|---|---|
| pgvector 的配置项全表、手动装配、DDL | https://docs.spring.io/spring-ai/reference/api/vectordbs/pgvector.html |
| `VectorStore` 接口、`SearchRequest`、**Metadata Filters**、**Partitioning a Shared Index**（多租户那一节）| https://docs.spring.io/spring-ai/reference/api/vectordbs.html |
| 相似度到底怎么算的 | https://docs.spring.io/spring-ai/reference/api/vectordbs/understand-vectordbs.html |
| 2.0 的 artifact 重命名（starter 名字变了）| https://docs.spring.io/spring-ai/reference/upgrade-notes.html |
| HNSW 的 `m` / `ef_construction` / `ef_search` 原始说明 | https://github.com/pgvector/pgvector |

---

## 12. 做完之后你能怎么讲

**一句话版**：

> 我把检索层从内存实现换成了 PostgreSQL + pgvector（HNSW），用同一套自建评测集验证 hit@1 没有退化；过程中修掉了 vector_id 不是 UUID、双数据源隔离、元数据过滤下推三个问题。

**追问预案**：

| 追问 | 答 |
|---|---|
| 为什么不用官方 starter | starter 复用 `spring.datasource`，我的主库是 MySQL，会连错库；所以手动装配独立 DataSource |
| HNSW 是什么 | 分层图，上层粗跳、第 0 层精搜，`ef_search` 控召回/延迟 |
| 换库后召回会掉吗 | 会，因为是近似检索。所以我用评测集回归，退化就调 `ef_search` |
| 向量库和 MySQL 怎么保证一致 | **不能保证**，是双写。现在靠"写失败标 FAILED + 回填脚本"补偿；要真正原子得把知识库表也搬进 PG，共用事务 |
| 为什么不直接上 Milvus | 十亿级才值得；单机要 etcd+MinIO 等四个组件，我这几百块数据属于过度设计 |

---

## 附：迁移前后对比总览

| 维度 | 迁移前 | 迁移后 |
|---|---|---|
| 存储 | 进程内存 Map | PostgreSQL 表 |
| 检索复杂度 | O(N) 暴力扫描 | O(log N) HNSW |
| 启动 | 加载 JSON 文件 | 无需加载，直接查询 |
| 多实例 | 各存各的 | 共享同一份 |
| 持久化代码 | 约 100 行（落盘/加载/重建）| **0 行** |
| 新增依赖 | 无 | pgvector 容器 + 2 个 jar |
| 召回率 | 100%（精确）| 近似，需评测验证 |
| 一致性 | 落盘文件可能滞后 | 双写，仍需补偿 |