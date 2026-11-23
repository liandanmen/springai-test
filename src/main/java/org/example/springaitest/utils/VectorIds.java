package org.example.springaitest.utils;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * 向量 id 生成规则。
 *
 * <p>pgvector 的主键是 uuid 类型，而 {@code kb_chunk.id} 是自增 Long。
 * 直接用数字 id 调 {@code vectorStore.add()} 会报
 * {@code invalid input syntax for type uuid: "31"}。
 *
 * <p>所以统一用「名字 UUID」做确定性映射：同一个块永远得到同一个 UUID。
 * 好处：
 * <ul>
 *   <li>幂等：回填脚本重复执行不会产生重复向量</li>
 *   <li>无需额外映射表：从 chunk id 就能算出向量 id</li>
 *   <li>上传流程和回填流程用同一处实现，不会漂移</li>
 * </ul>
 *
 * <p><b>改动这个前缀等于让历史向量全部对不上号</b>，除非重建索引。
 */
public final class VectorIds {

    /** 命名空间前缀，改它会导致已有数据的 id 全部变化 */
    private static final String NAMESPACE = "kb_chunk:";

    private VectorIds() {
    }

    /**
     * 由块主键推导向量 id。
     *
     * @param chunkId {@code kb_chunk.id}，不能为 null
     * @return 形如 {@code 3f2b...} 的 UUID 字符串
     */
    public static String of(Long chunkId) {
        if (chunkId == null) {
            throw new IllegalArgumentException("chunkId 不能为空");
        }
        return UUID.nameUUIDFromBytes((NAMESPACE + chunkId).getBytes(StandardCharsets.UTF_8)).toString();
    }
}