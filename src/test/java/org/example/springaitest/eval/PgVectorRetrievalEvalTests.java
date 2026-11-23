package org.example.springaitest.eval;

import org.example.springaitest.utils.KbChunking;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.pgvector.PgVectorStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.ai.vectorstore.pgvector.PgVectorStore.PgDistanceType.COSINE_DISTANCE;
import static org.springframework.ai.vectorstore.pgvector.PgVectorStore.PgIndexType.HNSW;

/**
 * 走<b>真实生产路径</b>的检索评测：pgvector + HNSW + {@code similaritySearch()}。
 *
 * <p>和 {@link RagRetrievalEvalTests} 的区别（重要）：
 * <ul>
 *   <li>旧评测：自己调 embedding HTTP 接口 + 手写余弦，<b>不经过向量库</b>，
 *       测的是"分块 + 精确 KNN"，换库对它毫无影响，跑多少次都是同一个数</li>
 *   <li>本评测：直接调用 {@code VectorStore.similaritySearch()}，走的就是线上那条路，
 *       所以能回答"换成 HNSW 之后召回有没有退化"这个问题</li>
 * </ul>
 *
 * <p>隔离措施：使用独立表 {@code vector_store_eval}，测试前后各自 DROP，
 * <b>不碰生产表 {@code vector_store}</b>。
 *
 * <p>没有 PG / 没有 API Key 时自动跳过，不污染日常 {@code mvn test}。
 */
@SpringBootTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named = "PG_VECTOR_PASSWORD", matches = ".+")
@EnabledIfEnvironmentVariable(named = "MYSQL_PASSWORD", matches = ".+")
@EnabledIfEnvironmentVariable(named = "OPENAI_API_KEY", matches = ".+")
class PgVectorRetrievalEvalTests {

    /** 与旧评测完全相同的语料，保证可比 */
    private static final List<String> CORPUS = List.of("airfryer.txt", "company.txt", "faq.txt");

    /** 独立评测表，避免污染生产数据 */
    private static final String TABLE = "vector_store_eval";

    /** 多租户隔离测试用的独立表 */
    private static final String FILTER_TABLE = "vector_store_eval_filter";

    /** 与生产一致：KbProperties 默认 300 / 5 / 0.30 */
    private static final int CHUNK_SIZE = 300;
    private static final int TOP_K = 5;
    private static final double THRESHOLD = 0.30;

    /** 离线基线（旧评测 A 组，见 RAG_EVAL.md），用于对照 */
    private static final double BASELINE_HIT1 = 93.0;
    private static final double BASELINE_HIT3 = 100.0;
    private static final double BASELINE_AVG = 3.3;

    @Autowired
    @Qualifier("vectorDataSource")
    private DataSource vectorDataSource;

    @Autowired
    private EmbeddingModel embeddingModel;

    private JdbcTemplate jdbc;
    private PgVectorStore evalStore;
    private List<Question> questions;
    private int chunkCount;

    record Question(String text, String keyword) {
    }

    @BeforeAll
    void prepare() throws Exception {
        jdbc = new JdbcTemplate(vectorDataSource);
        jdbc.execute("DROP TABLE IF EXISTS public." + TABLE);          // 每次从干净状态开始

        // 显式建表：实测 PgVectorStore 的 initializeSchema(true) 在自定义表名下并不会建表，
        // 依赖它会得到 "relation does not exist"。自己建最可靠，也顺便把 schema 写明白。
        createVectorTable(TABLE);

        evalStore = buildStore(TABLE);

        List<Document> docs = new ArrayList<>();
        for (String name : CORPUS) {
            List<Document> chunks = KbChunking.splitToDocuments(readResource("/eval/corpus/" + name), CHUNK_SIZE);
            for (int i = 0; i < chunks.size(); i++) {
                docs.add(new Document(chunks.get(i).getText(), Map.of(
                        "doc", name,
                        "chunkIndex", i)));
            }
        }
        chunkCount = docs.size();
        evalStore.add(docs);

        questions = loadQuestions();

        long rows = jdbc.queryForObject("SELECT count(*) FROM public." + TABLE, Long.class);
        System.out.printf("%n[pgvector 评测] 写入 %d 个块，表内 %d 行，问题 %d 条%n", chunkCount, rows, questions.size());
        assertEquals(chunkCount, rows, "写入行数与块数不一致，说明有文档没进库");
    }

    @AfterAll
    void cleanUp() {
        if (jdbc != null) {
            jdbc.execute("DROP TABLE IF EXISTS public." + TABLE);
            jdbc.execute("DROP TABLE IF EXISTS public." + FILTER_TABLE);
        }
    }

    /**
     * 多租户隔离：元数据过滤必须真的下推到 PG。
     *
     * <p>如果过滤是在应用层做的（post-filter），或者根本没生效，用户就会搜到别人的文档——
     * 这是安全事故，不是 bug。这里用<b>完全相同的内容</b>给两个租户各写一条：
     * 向量一模一样（相似度都是 1.0），能区分开就说明过滤真的在 SQL 里生效了。
     */
    @Test
    @DisplayName("userId 过滤必须下推到 PG，否则多租户隔离失效")
    void tenantFilterIsolation() {
        createVectorTable(FILTER_TABLE);
        PgVectorStore store = buildStore(FILTER_TABLE);

        String sameContent = "公司差旅报销需要提供发票和行程单，审批通过后七个工作日到账";
        store.add(List.of(
                new Document(sameContent, Map.of("userId", "1")),
                new Document(sameContent, Map.of("userId", "2"))));

        List<Document> tenant1 = store.similaritySearch(SearchRequest.builder()
                .query("差旅报销需要什么材料")
                .topK(5)
                .similarityThreshold(0.0)
                .filterExpression("userId == '1'")
                .build());
        List<Document> tenant2 = store.similaritySearch(SearchRequest.builder()
                .query("差旅报销需要什么材料")
                .topK(5)
                .similarityThreshold(0.0)
                .filterExpression("userId == '2'")
                .build());

        assertFalse(tenant1.isEmpty(), "租户 1 一条都没召回，过滤条件可能写错了");
        assertFalse(tenant2.isEmpty(), "租户 2 一条都没召回，过滤条件可能写错了");
        assertTrue(tenant1.stream().allMatch(d -> "1".equals(d.getMetadata().get("userId"))),
                "租户 1 搜到了别人的文档：" + tenant1.stream().map(Document::getMetadata).toList());
        assertTrue(tenant2.stream().allMatch(d -> "2".equals(d.getMetadata().get("userId"))),
                "租户 2 搜到了别人的文档：" + tenant2.stream().map(Document::getMetadata).toList());

        System.out.printf("%n[多租户过滤] 租户1 召回 %d 条，租户2 召回 %d 条，互不串号%n",
                tenant1.size(), tenant2.size());
    }

    private void createVectorTable(String table) {
        jdbc.execute("CREATE EXTENSION IF NOT EXISTS vector");
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS public.%s (
                    id        uuid PRIMARY KEY DEFAULT gen_random_uuid(),
                    content   text,
                    metadata  json,
                    embedding vector(1024)
                )
                """.formatted(table));
        jdbc.execute("""
                CREATE INDEX IF NOT EXISTS %s_embedding_idx
                    ON public.%s USING hnsw (embedding vector_cosine_ops)
                """.formatted(table, table));
    }

    private PgVectorStore buildStore(String table) {
        return PgVectorStore.builder(jdbc, embeddingModel)
                .dimensions(1024)
                .distanceType(COSINE_DISTANCE)
                .indexType(HNSW)
                .initializeSchema(false)      // 表已手工建好，这里不再让它猜
                .vectorTableName(table)
                .build();
    }

    @Test
    @DisplayName("pgvector + HNSW 的召回不低于离线基线")
    void pgvectorPathRecall() {
        int hit1 = 0;
        int hit3 = 0;
        int empty = 0;
        int recalled = 0;
        List<String> missed = new ArrayList<>();
        double lowestScore = 1.0;

        for (Question q : questions) {
            List<Document> hits = evalStore.similaritySearch(SearchRequest.builder()
                    .query(q.text())
                    .topK(TOP_K)
                    .similarityThreshold(THRESHOLD)
                    .build());

            recalled += hits.size();
            if (hits.isEmpty()) {
                empty++;
            } else {
                for (Document d : hits) {
                    Double score = d.getScore();
                    if (score != null) {
                        lowestScore = Math.min(lowestScore, score);
                    }
                }
            }

            boolean first = !hits.isEmpty() && hits.get(0).getText().contains(q.keyword());
            boolean inTop3 = hits.stream().limit(3).anyMatch(d -> d.getText().contains(q.keyword()));

            if (first) hit1++;
            if (inTop3) hit3++;
            else missed.add(q.text());
        }

        double r1 = hit1 * 100.0 / questions.size();
        double r3 = hit3 * 100.0 / questions.size();
        double avg = recalled * 1.0 / questions.size();

        StringBuilder table = new StringBuilder();
        table.append("\n### 检索路径对比（同一套语料 / 同一批问题）\n\n");
        table.append("| 路径 | 块数 | 平均召回 | hit@1 | hit@3 | 空召回 |\n");
        table.append("|---|---|---|---|---|---|\n");
        table.append("| 离线基线（旧评测，精确余弦） | 7 | %.1f | %.0f%% | %.0f%% | 0 |\n"
                .formatted(BASELINE_AVG, BASELINE_HIT1, BASELINE_HIT3));
        table.append("| **生产路径（pgvector + HNSW）** | %d | %.1f | %.0f%% (%d/%d) | %.0f%% (%d/%d) | %d |\n"
                .formatted(chunkCount, avg, r1, hit1, questions.size(), r3, hit3, questions.size(), empty));
        if (!missed.isEmpty()) {
            table.append("| ↑ 未进前 3：").append(String.join(" / ", missed)).append(" |||||\n");
        }
        table.append("\n最低召回分数 = %.3f（阈值 %.2f，若低于阈值说明过滤没生效）\n"
                .formatted(lowestScore, THRESHOLD));
        System.out.println(table);

        assertAllValid(r1, r3, empty, lowestScore);
    }

    private void assertAllValid(double r1, double r3, int empty, double lowestScore) {
        // 底线：HNSW 是近似检索，允许比精确基线低一点，但不能崩
        assertTrue(r1 >= 80, "hit@1 只有 " + r1 + "%，低于 80% 底线，检查 ef_search / 距离度量 / 维度");
        assertTrue(r3 >= 90, "hit@3 只有 " + r3 + "%，低于 90% 底线");
        assertEquals(0, empty, "出现空召回：可能是阈值语义变了，或向量没真正写入");
        assertTrue(lowestScore >= THRESHOLD - 1e-6,
                "返回了低于阈值的分数 " + lowestScore + "，说明 similarityThreshold 没有生效");
    }

    // ==================== 数据加载 ====================

    private List<Question> loadQuestions() throws Exception {
        List<Question> questions = new ArrayList<>();
        for (String line : readResource("/eval/questions.tsv").split("\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
            String[] parts = trimmed.split("\t");
            if (parts.length < 2) {
                throw new IllegalStateException("评测集格式错误（需要 问题<TAB>关键词）：" + line);
            }
            questions.add(new Question(parts[0].trim(), parts[1].trim()));
        }
        return questions;
    }

    private String readResource(String path) throws Exception {
        try (InputStream in = getClass().getResourceAsStream(path)) {
            if (in == null) throw new IllegalStateException("找不到资源：" + path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}