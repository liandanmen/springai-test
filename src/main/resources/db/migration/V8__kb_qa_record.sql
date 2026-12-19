-- 知识库文档问答历史记录：每次 /api/kb/ask 或 /api/kb/ask/stream 完成时写一条
-- 说明：之前的文档问答不落库（只打日志），这张表用来回看「问了什么、答了什么、引用了哪些来源」。
create table if not exists kb_qa_record
(
    id           bigint       not null auto_increment primary key,
    user_id      bigint       not null comment '提问的用户 ID',
    question     text         not null comment '用户问题',
    answer       text         null comment '模型回答',
    found        tinyint(1)   not null default 0 comment '是否带引用依据：1 有，0 无',
    source_count int          not null default 0 comment '引用来源数量',
    source_json  json         null comment '引用来源快照（index/documentId/fileName/chunkIndex/score）',
    elapsed_ms   int          null comment '问答耗时（毫秒）',
    created_at   timestamp    not null default current_timestamp comment '提问时间',
    index idx_kb_qa_record_user_created (user_id, created_at),
    index idx_kb_qa_record_user_id (user_id, id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT = '知识库文档问答历史记录';
