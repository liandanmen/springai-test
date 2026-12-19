package org.example.springaitest.service;

import org.example.springaitest.dto.KbAskResponse;
import org.example.springaitest.dto.KbDocumentVO;
import org.example.springaitest.dto.KbIndexResult;
import org.example.springaitest.dto.KbQaRecordVO;
import org.example.springaitest.dto.KbSearchHit;
import reactor.core.publisher.Flux;

import java.util.List;

public interface DocumentIndexService {
    KbIndexResult index(Long userId, String fileName, String rawContent);
    List<KbSearchHit> search(Long userId, String question);
    KbAskResponse ask(Long userId, String hits);
    Flux<String> askStream(String question, List<KbSearchHit> hits);
    List<KbDocumentVO> list(Long userId);
    String delete(Long userId,Long documentId);

    /** 记录一次文档问答历史（失败只打日志，不影响回答） */
    void recordQa(Long userId, String question, String answer, boolean found,
                  List<KbSearchHit> sources, long elapsedMs);

    /** 当前用户的文档问答历史，按时间倒序，最多 limit 条 */
    List<KbQaRecordVO> qaHistory(Long userId, int limit);
}


