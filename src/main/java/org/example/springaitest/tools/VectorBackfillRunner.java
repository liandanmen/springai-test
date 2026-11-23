package org.example.springaitest.tools;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.springaitest.mapper.KbChunkMapper;
import org.example.springaitest.pojo.KbChunk;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.EmbeddedDocument;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Slf4j
@RequiredArgsConstructor
@Component
@ConditionalOnProperty(name = "app.vector-backfill", havingValue = "true")
public class VectorBackfillRunner implements ApplicationRunner {
    private final KbChunkMapper chunkMapper;
    private final VectorStore vectorStore;
    private final EmbeddingModel embeddingModel;
    public void run(ApplicationArguments args) {
        List<KbChunk> kbChunks = chunkMapper.selectList(Wrappers.<KbChunk>lambdaQuery());
        log.info("开始回填向量数据，共{}条数据", kbChunks.size());
        int ok=0;
        for (KbChunk c : kbChunks){
            UUID uuid = UUID.nameUUIDFromBytes(("kb_chunk:"+c.getId()).getBytes(StandardCharsets.UTF_8));
            // 创建文档
            Document doc = new Document(uuid.toString(), c.getContent(), Map.of(
                    "userId", String.valueOf(c.getUserId()),
                    "documentId", String.valueOf(c.getDocumentId()),
                    "chunkIndex", c.getChunkIndex()));
            // 获取文档向量
            float[] vector = embeddingModel.embed(c.getContent());
            // 将文档和向量保存到向量数据库
            vectorStore.upsert(List.of(new EmbeddedDocument(doc, vector)));
            // 更新文档的 vector_id
            c.setVectorId(uuid.toString());
            chunkMapper.updateById(c);
            ok++;

        }
        log.info("向量数据回填完成，共{}条数据写入pgvector并且回写vector_id", ok);
    }
}
