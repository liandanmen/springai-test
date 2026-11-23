package org.example.springaitest.tools;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.springaitest.mapper.KbChunkMapper;
import org.example.springaitest.pojo.KbChunk;
import org.example.springaitest.utils.VectorIds;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.EmbeddedDocument;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * 一次性回填：把 {@code kb_chunk} 里的存量块写进 pgvector，并回写 UUID 到 {@code vector_id}。
 *
 * <p>只在显式开启时执行：{@code --app.vector-backfill=true}
 *
 * <p>用 {@code upsert} 而不是 {@code add}，因为 upsert 对相同 id 是覆盖语义，
 * 重复执行不会产生重复向量。
 *
 * <p>单个块失败只记日志、继续处理下一个：否则一条脏数据会让整个应用起不来。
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
        log.warn("开始回填向量数据，共 {} 个块", chunks.size());

        int ok = 0;
        int failed = 0;

        for (KbChunk c : chunks) {
            try {
                // 与正常上传流程共用同一套 id 规则，避免两边漂移
                String vectorId = VectorIds.of(c.getId());

                Document doc = new Document(vectorId, c.getContent(), Map.of(
                        "userId", String.valueOf(c.getUserId()),
                        "documentId", String.valueOf(c.getDocumentId()),
                        "chunkIndex", c.getChunkIndex()));

                float[] vector = embeddingModel.embed(c.getContent());
                vectorStore.upsert(List.of(new EmbeddedDocument(doc, vector)));

                c.setVectorId(vectorId);
                chunkMapper.updateById(c);
                ok++;
            } catch (Exception e) {
                failed++;
                log.error("回填失败 chunkId={} documentId={}", c.getId(), c.getDocumentId(), e);
            }
        }

        log.warn("向量数据回填完成：成功 {} 个，失败 {} 个", ok, failed);
    }
}