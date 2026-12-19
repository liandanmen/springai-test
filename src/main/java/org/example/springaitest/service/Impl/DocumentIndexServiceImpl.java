package org.example.springaitest.service.Impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.springaitest.constant.KbPrompt;
import org.example.springaitest.constant.MessageConstant;
import org.example.springaitest.config.KbProperties;
import org.example.springaitest.exception.BaseException;
import org.example.springaitest.dto.*;
import org.example.springaitest.mapper.KbChunkMapper;
import org.example.springaitest.mapper.KbDocumentMapper;
import org.example.springaitest.mapper.KbQaRecordMapper;
import org.example.springaitest.pojo.KbChunk;
import org.example.springaitest.pojo.KbDocument;
import org.example.springaitest.pojo.KbQaRecord;
import org.example.springaitest.service.DocumentIndexService;
import org.example.springaitest.service.SensitiveWordEngine;
import org.example.springaitest.service.SensitiveWordService;
import org.example.springaitest.utils.KbChunking;
import org.example.springaitest.utils.VectorIds;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

import static org.example.springaitest.constant.MessageConstant.EMPTY_ANSWER;

@Slf4j
@Service
@RequiredArgsConstructor
public class DocumentIndexServiceImpl implements DocumentIndexService {
    private final KbDocumentMapper kbDocumentMapper;
    private final KbChunkMapper kbChunkMapper;
    private final KbQaRecordMapper kbQaRecordMapper;
    private final ObjectMapper objectMapper;
    private final SensitiveWordService sensitiveWordService;
    private final VectorStore vectorStore;
    private final KbProperties kbProperties;

    private static final DateTimeFormatter QA_TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    @Qualifier("kbAnswerClient")
    private final ChatClient kbAnswerClient;

    /*
     * 文档索引服务
     * 负责将文档索引到向量数据库
     *
     * 为什么加 @Transactional：
     *   kb_document 和 kb_chunk 在 MySQL，向量在 PostgreSQL，两个库没法放进一个本地事务。
     *   如果不加事务，向量化（调百炼接口）失败时，MySQL 里的文档和分块已经提交了，
     *   列表里会出现一篇"存在但永远检索不到"的幽灵文档——之前就踩过这个坑。
     *   加上事务后，异常会让 MySQL 的写入整体回滚，用户看到的是"上传失败"，列表里什么都不留。
     *
     * 注意：向量库不在这个事务里，所以下面 catch 里还要手动删一次残留向量（补偿）。
     * */
    @Transactional(rollbackFor = Exception.class)
    public KbIndexResult index(Long userId, String fileName, String rawContent) {
        long start = System.currentTimeMillis();
        log.info("开始索引 userId={} 文件名={} 原始字符数={}",
                userId, fileName, rawContent == null ? 0 : rawContent.length());

        if (rawContent == null || rawContent.isBlank()) {
            log.warn("索引中止：内容为空 userId={} 文件名={}", userId, fileName);
            throw new BaseException("文档内容为空");
        }

        // 清洗 + 分块：纯逻辑抽到 KbChunking，便于单测和评测换参数
        // 块大小从配置读（默认 300，值来自 RAG_EVAL.md 的评测结论）
        String cleanedContent = KbChunking.cleanText(rawContent);
        List<Document> chunks = KbChunking.splitToDocuments(cleanedContent, kbProperties.chunkSize());

        // 3. 块级敏感词过滤：BLOCK 整块丢弃、MASK 块内打码、REVIEW 放行并记日志
        //    为什么按块而不是按整篇：整篇里有一个 BLOCK 词就拒收，会误杀正常文档
        List<String> keptContents = new ArrayList<>();
        int dropped = 0;
        for (int i = 0; i < chunks.size(); i++) {
            String text = chunks.get(i).getText();
            SensitiveWordEngine.ScanResult scan = sensitiveWordService.scan(text);
            List<String> words = scan.hits().stream().map(SensitiveWordEngine.Hit::word).toList();

            if (scan.blocked()) {
                dropped++;
                log.warn("第 {} 块命中 BLOCK 敏感词，整块丢弃 userId={} 文件名={} 字数={} 命中={}",
                        i, userId, fileName, text.length(), words);
                continue;
            }
            if (!words.isEmpty()) {
                log.info("第 {} 块命中敏感词，MASK 已打码 / REVIEW 放行 userId={} 文件名={} 命中={}",
                        i, userId, fileName, words);
            }
            keptContents.add(scan.masked());
        }

        /*4. insert kb_document(user_id, file_name, char_count, chunk_count)
        拿到 documentId*/

        if (keptContents.isEmpty()) {
            log.warn("索引中止：全部块均命中 BLOCK 敏感词 userId={} 文件名={} 原块数={}",
                    userId, fileName, chunks.size());
            throw new BaseException(MessageConstant.DOC_ALL_BLOCKED);
        }

        KbDocument document = new KbDocument();
        document.setUserId(userId);
        document.setFileName(fileName);
        document.setCharCount(cleanedContent.length());
        document.setStatus("INDEX");
        document.setChunkCount(keptContents.size());
        kbDocumentMapper.insert(document);
        Long documentId = document.getId();

        // 5 + 6. 一块一块入库，同时攒向量 Document
        List<Document> vectorDocs = new ArrayList<>();

        for (int i = 0; i < keptContents.size(); i++) {
            String content = keptContents.get(i);

            KbChunk kbChunk = new KbChunk();
            kbChunk.setDocumentId(documentId);
            kbChunk.setUserId(userId);
            kbChunk.setChunkIndex(i);                     // ★ 用 i，不用 indexOf
            kbChunk.setContent(content);
            kbChunkMapper.insert(kbChunk);                // 自增主键自动回填到 kbChunk.id

            // ★ pgvector 主键是 uuid，不能直接用数字 id，见 VectorIds
            String vectorId = VectorIds.of(kbChunk.getId());
            kbChunk.setVectorId(vectorId);
            kbChunkMapper.updateById(kbChunk);

            vectorDocs.add(new Document(
                    vectorId,
                    content,
                    Map.of(
                            "userId", String.valueOf(userId),        // ★ 统一存字符串
                            "documentId", String.valueOf(documentId),
                            "fileName", fileName,
                            "chunkIndex", i)));                      // ★ 用 i
        }
        // 6+7. 批量加向量（★ 只调一次！调两次 = 重复 embedding + 重复向量 + 双倍计费）
        // 向量化失败时：MySQL 由 @Transactional 回滚，向量库需要手动补偿删除
        try {
            if (!vectorDocs.isEmpty()) {
                vectorStore.add(vectorDocs);
            }
        } catch (Exception e) {
            log.error("向量化失败，本次索引整体回滚 userId={} documentId={} 块数={}",
                    userId, documentId, vectorDocs.size(), e);
            // 补偿：vectorStore.add 可能写进去了一部分，按 id 尽力删掉，删不掉就留日志
            deleteVectorsQuietly(vectorDocs.stream().map(Document::getId).toList());
            // 抛 BaseException 而不是原异常：让用户看到一句人话，异常细节留在日志里
            throw new BaseException("文档向量化失败，请稍后重试");
        }

        document.setStatus("INDEXED");
        kbDocumentMapper.updateById(document);

        log.info("索引完成 userId={} 文件名={} documentId={} 字符数={} 原切分块数={} 入库块数={} 丢弃块数={} 状态={} 耗时={}ms",
                userId, fileName, documentId, cleanedContent.length(), chunks.size(),
                keptContents.size(), dropped, document.getStatus(),
                System.currentTimeMillis() - start);

        return new KbIndexResult(documentId, keptContents.size(), cleanedContent.length());
    }

    /*
     * 文档搜索服务
     * 负责从向量数据库中搜索相似的文档
     * */
    public List<KbSearchHit> search(Long userId, String question) {
        long start = System.currentTimeMillis();

        // 1. 带过滤条件的检索（只查自己的）
        List<Document> docs = vectorStore.similaritySearch(
                SearchRequest.builder()
                        .query(question)
                        .topK(kbProperties.topK())
                        .similarityThreshold(kbProperties.similarityThreshold())   // 相关向量阈值，默认值来自评测
                        .filterExpression("userId == '" + userId + "'") // ← 租户隔离
                        .build());

        // 2. 先按分数降序，再顺序编号
        //    ★ index 必须和最终顺序一致：前端靠 [n] 跳引用，编号错了就跳错
        List<Document> sorted = docs.stream()
                .sorted(Comparator.comparingDouble(
                        (Document d) -> d.getScore() == null ? 0.0 : d.getScore()).reversed())
                .toList();

        List<KbSearchHit> base = new ArrayList<>();
        for (Document doc : sorted) {
            Map<String, Object> md = doc.getMetadata() == null ? Map.of() : doc.getMetadata();
            Object v = md.get("documentId");
            if (v == null) {
                // 元数据不完整 → 跳过这条，不能让整次检索抛异常
                log.warn("向量元数据缺少 documentId，已跳过 vectorId={}", doc.getId());
                continue;
            }
            Long docId = Long.valueOf(v.toString());
            Object ci = md.get("chunkIndex");
            int chunkIndex = ci == null ? 0 : Integer.parseInt(ci.toString());
            double score = doc.getScore() == null ? 0.0 : doc.getScore();
            base.add(new KbSearchHit(base.size() + 1, doc.getText(), score, docId, null, chunkIndex));
        }

        // 3. 收集 documentId，一次性查 kb_document 做 id -> fileName 映射
        Set<Long> docIds = base.stream()
                .map(KbSearchHit::documentId)
                .collect(Collectors.toSet());
        Map<Long, String> idToFileName = docIds.isEmpty()
                ? Map.of()
                : kbDocumentMapper.selectBatchIds(docIds).stream()
                .collect(Collectors.toMap(KbDocument::getId, KbDocument::getFileName));

        List<KbSearchHit> hits = base.stream()
                .map(h -> new KbSearchHit(h.index(), h.content(), h.score(), h.documentId(),
                        idToFileName.get(h.documentId()), h.chunkIndex()))
                .toList();

        double top = hits.isEmpty() ? 0.0 : hits.get(0).score();
        log.info("检索完成 userId={} 问题长度={} 召回={} 最高分={} 阈值={} topK={} 耗时={}ms",
                userId, question == null ? 0 : question.length(), hits.size(),
                String.format("%.3f", top), kbProperties.similarityThreshold(), kbProperties.topK(),
                System.currentTimeMillis() - start);

        return hits;
    }


    /*
     * 问题回答服务
     * 负责根据用户问题从向量数据库中搜索相似的文档并返回答案
     * */
    @Override
    public KbAskResponse ask(Long userId, String trim) {
        long start = System.currentTimeMillis();

        //首先检索
        List<KbSearchHit> searchHits = search(userId, trim);
        if (searchHits.isEmpty()) {   //未检索到直接返回不调模型
            long elapsed = System.currentTimeMillis() - start;
            log.info("问答结束（未召回，未调用模型）userId={} 耗时={}ms", userId, elapsed);
            // 没召回也记一条历史，方便回看"问了但没答案"的问题
            recordQa(userId, trim, EMPTY_ANSWER, false, List.of(), elapsed);
            return new KbAskResponse(false, EMPTY_ANSWER, List.of());  //集合类型不能返回null，前端回NPE
        }

        //调模型（拼资料统一走 buildUserMessage，别在两处各拼一遍）
        String answer = kbAnswerClient.prompt()
                .system(KbPrompt.KB_SYSTEM)          //文档问答规则
                .user(buildUserMessage(trim, searchHits))
                .call()
                .content();

        // 模型引用了资料 → 说明它找到了依据
        boolean cited = answer != null && answer.matches("(?s).*\\[\\d+\\].*");
        long elapsed = System.currentTimeMillis() - start;
        log.info("问答完成 userId={} 召回={} 有引用={} 答案长度={} 耗时={}ms",
                userId, searchHits.size(), cited,
                answer == null ? 0 : answer.length(), elapsed);
        List<KbSearchHit> citedHits = cited ? searchHits : List.of();
        recordQa(userId, trim, answer, cited, citedHits, elapsed);
        return new KbAskResponse(cited, answer, citedHits);
    }

    /**
     * 写一条文档问答历史（kb_qa_record）。
     * 历史记录只是"附带功能"：写入失败绝不能影响回答本身，所以内部捕获异常只记日志。
     */
    @Override
    public void recordQa(Long userId, String question, String answer, boolean found,
                         List<KbSearchHit> sources, long elapsedMs) {
        try {
            KbQaRecord record = new KbQaRecord();
            record.setUserId(userId);
            record.setQuestion(question);
            record.setAnswer(answer);
            record.setFound(found);
            record.setSourceCount(sources == null ? 0 : sources.size());
            if (sources != null && !sources.isEmpty()) {
                // 只存引用的元信息，不重复存原文正文（原文在 kb_chunk 里）
                List<Map<String, Object>> brief = sources.stream().map(h -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("index", h.index());
                    m.put("documentId", h.documentId());
                    m.put("fileName", h.fileName());
                    m.put("chunkIndex", h.chunkIndex());
                    m.put("score", h.score());
                    return m;
                }).toList();
                record.setSourceJson(objectMapper.writeValueAsString(brief));
            }
            record.setElapsedMs((int) Math.min(Integer.MAX_VALUE, Math.max(0, elapsedMs)));
            kbQaRecordMapper.insert(record);
        } catch (Exception e) {
            log.warn("记录文档问答历史失败 userId={} 问题长度={}",
                    userId, question == null ? 0 : question.length(), e);
        }
    }

    @Override
    public List<KbQaRecordVO> qaHistory(Long userId, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 100));
        List<KbQaRecord> records = kbQaRecordMapper.selectList(
                Wrappers.<KbQaRecord>lambdaQuery()
                        .eq(KbQaRecord::getUserId, userId)
                        .orderByDesc(KbQaRecord::getId)
                        .last("LIMIT " + safeLimit));
        return records.stream()
                .map(r -> new KbQaRecordVO(
                        r.getId(),
                        r.getQuestion(),
                        r.getAnswer(),
                        Boolean.TRUE.equals(r.getFound()),
                        r.getSourceCount() == null ? 0 : r.getSourceCount(),
                        r.getSourceJson(),
                        r.getElapsedMs(),
                        r.getCreatedAt() == null ? null : r.getCreatedAt().format(QA_TIME_FMT)))
                .toList();
    }

    @Override
    public Flux<String> askStream(String question, List<KbSearchHit> hits) {
        return kbAnswerClient.prompt()
                .system(KbPrompt.KB_SYSTEM)
                .user(buildUserMessage(question, hits))
                .stream()
                .content();
    }

    //列表
    public List<KbDocumentVO> list(Long userId) {
        return kbDocumentMapper.selectList(
                        Wrappers.<KbDocument>lambdaQuery()
                                .eq(KbDocument::getUserId, userId)
                                .orderByDesc(KbDocument::getId))
                .stream()
                .map(d -> new KbDocumentVO(
                        d.getId(),
                        d.getFileName(),
                        d.getChunkCount(),
                        d.getCharCount(),
                        d.getStatus(),
                        d.getCreateAt()))
                .toList();
    }

    /** 尽力删除向量；失败只记日志，不能因为"清理失败"掩盖掉真正的原始错误 */
    private void deleteVectorsQuietly(List<String> vectorIds) {
        if (vectorIds == null || vectorIds.isEmpty()) {
            return;
        }
        try {
            vectorStore.delete(vectorIds);
        } catch (Exception cleanupError) {
            log.warn("清理残留向量失败，可能产生孤儿向量 vectorIds={}", vectorIds, cleanupError);
        }
    }

    //文档删除
    /*
     * 先删向量、再删 MySQL，两步都放在事务里。
     * 顺序不能反：如果先删 MySQL 再删向量，删向量失败时向量还在，
     * 检索会命中一群"文档已经不存在"的片段，组装提示词时 fileName 是 null。
     * 反过来删，最坏情况是"文档还在、向量没了"，重试一次删除就能恢复。
     * */
    @Transactional(rollbackFor = Exception.class)
    public String delete(Long userId,Long documentId){
        //首先校验
        KbDocument kbDocument = kbDocumentMapper.selectOne(Wrappers.<KbDocument>lambdaQuery()
                .eq(KbDocument::getUserId, userId)
                .eq(KbDocument::getId, documentId));
        if (kbDocument==null){
            log.warn("删除失败：文档不存在或不属于该用户 userId={} documentId={}", userId, documentId);
            throw new BaseException("文档不存在");
        }
        //找出所有向量，首先删除向量，再删数据库
        List<KbChunk> kbChunks = kbChunkMapper.selectList(Wrappers.<KbChunk>lambdaQuery()
                .eq(KbChunk::getDocumentId, documentId));
        List<String> vectorIds = kbChunks.stream().map(KbChunk::getVectorId).filter(Objects::nonNull).toList();

        if (!vectorIds.isEmpty()){
            vectorStore.delete(vectorIds);
        }
        kbChunkMapper.delete(Wrappers.<KbChunk>lambdaQuery().eq(KbChunk::getDocumentId, documentId));
        kbDocumentMapper.deleteById(documentId);


        log.info("删除文档 userId={} documentId={} 文件名={} 删除块数={} 删除向量数={}",
                userId, documentId, kbDocument.getFileName(), kbChunks.size(), vectorIds.size());
        return MessageConstant.DELETE_SUCCESS;
    }


    private String buildUserMessage(String question, List<KbSearchHit> hits) {
        //拼资料，编号与 refs 下标严格对应（从 1 开始）
        StringBuilder ctx = new StringBuilder();
        for (KbSearchHit h : hits) {
            ctx.append("[").append(h.index()).append("] 来自 ")
                    .append(h.fileName()).append(" 第").append(h.chunkIndex() + 1).append("段\n")
                    .append(h.content()).append("\n\n");
        }
        return "资料：\n" + ctx + "\n用户问题：" + question;
    }
}
