package org.example.springaitest.pojo;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 知识库文档问答历史记录（对应 kb_qa_record 表） */
@Data
@TableName("kb_qa_record")
public class KbQaRecord {
    @TableId(type = IdType.AUTO)
    private Long id;

    @TableField("user_id")
    private Long userId;

    private String question;
    private String answer;
    private Boolean found;

    @TableField("source_count")
    private Integer sourceCount;

    /** 引用来源快照 JSON（index/documentId/fileName/chunkIndex/score） */
    @TableField("source_json")
    private String sourceJson;

    @TableField("elapsed_ms")
    private Integer elapsedMs;

    @TableField("created_at")
    private LocalDateTime createdAt;
}
