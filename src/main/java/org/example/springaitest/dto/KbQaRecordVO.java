package org.example.springaitest.dto;

/** 文档问答历史记录（给前端 / App 展示用） */
public record KbQaRecordVO(
        Long id,
        String question,
        String answer,
        boolean found,
        int sourceCount,
        String sourceJson,
        Integer elapsedMs,
        String createdAt
) {
}
