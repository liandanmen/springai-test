package org.example.springaitest.utils;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 向量 id 规则的回归测试。
 *
 * <p>这条规则一旦变了，历史向量全部对不上号（删除、覆盖都会失配），
 * 所以用测试把它焊死。
 */
class VectorIdsTests {

    @Test
    @DisplayName("同一个 chunkId 必须得到同一个 UUID（幂等，回填可重复执行）")
    void deterministic() {
        assertEquals(VectorIds.of(27L), VectorIds.of(27L));
    }

    @Test
    @DisplayName("不同 chunkId 必须得到不同 UUID")
    void distinct() {
        assertNotEquals(VectorIds.of(27L), VectorIds.of(28L));
    }

    @Test
    @DisplayName("产物必须是合法 UUID，否则 pgvector 的 uuid 主键会拒绝")
    void validUuid() {
        String id = VectorIds.of(1L);
        assertAll(
                () -> assertEquals(36, id.length()),
                // 能解析回来就说明格式合法
                () -> assertEquals(id, UUID.fromString(id).toString())
        );
    }

    @Test
    @DisplayName("null 直接拒绝，而不是静默生成一个错误的 id")
    void rejectNull() {
        assertThrows(IllegalArgumentException.class, () -> VectorIds.of(null));
    }
}