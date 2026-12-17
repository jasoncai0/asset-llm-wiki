package site.jasoncai.assetwiki.service;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 别名匹配键与 probe 生成的纯单元测试，不依赖 Spring 或数据库。 */
class AliasNormalizerTest {

    @Test
    void shouldNormalizeWithoutChangingTheMatchingContract() {
        assertEquals("acme 星河", AliasNormalizer.normalize("  ＡＣＭＥ（中国）·星河  "));
        assertEquals("星河 饮品", AliasNormalizer.normalize("星河(旧名)/饮品"));
        assertEquals("acme 星河", AliasNormalizer.normalize("ACME【注释】星河"));
    }

    @Test
    void shouldDropEmptyStopWordAndTooShortAliases() {
        assertEquals("", AliasNormalizer.normalize(null));
        assertEquals("", AliasNormalizer.normalize("  "));
        assertEquals("", AliasNormalizer.normalize("品牌"));
        assertEquals("", AliasNormalizer.normalize("A"));
        assertEquals("", AliasNormalizer.normalize("（注释）"));
    }

    @Test
    void shouldGenerateSubstringTermAndWholeQueryProbes() {
        List<String> probes = AliasNormalizer.probes("星河 漫游猫");

        assertTrue(probes.contains("星河"));
        assertTrue(probes.contains("漫游猫"));
        assertTrue(probes.contains("星河漫游猫"));
        assertTrue(probes.contains("星河 漫游猫"));
        assertEquals(probes.size(), new HashSet<>(probes).size(), "probe 不应重复");
        assertFalse(probes.isEmpty());
    }

    @Test
    void shouldCapProbesAtFourHundred() {
        StringBuilder query = new StringBuilder();
        for (int i = 0; i < 30; i++) {
            if (i > 0) {
                query.append(' ');
            }
            query.append(String.format("word%06d", i));
        }

        List<String> probes = AliasNormalizer.probes(query.toString());

        assertEquals(400, probes.size());
        assertTrue(probes.stream().allMatch(p -> p != null && !p.isBlank()));
    }
}
