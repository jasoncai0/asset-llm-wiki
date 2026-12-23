package site.jasoncai.assetwiki.service;

import site.jasoncai.assetwiki.domain.AssetAliasEntity;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;

/**
 * 基于 Aho-Corasick 自动机的多模式品牌别名匹配器：
 * 构建复杂度 O(sum(|alias|))，匹配复杂度 O(|query|)，彻底消除长度 2..8 滑动窗口 380 上限导致的长句漏召回。
 */
public final class AhoCorasickAliasMatcher {

    private static final class TrieNode {
        final Map<Character, TrieNode> next = new HashMap<>();
        TrieNode fail;
        final List<AssetAliasEntity> outputs = new ArrayList<>();
    }

    private final TrieNode root = new TrieNode();
    private final int patternCount;

    private AhoCorasickAliasMatcher(List<AssetAliasEntity> aliases) {
        int count = 0;
        for (AssetAliasEntity alias : aliases) {
            if (alias == null || alias.getNormalizedAlias() == null || alias.getNormalizedAlias().isBlank()) {
                continue;
            }
            String compact = alias.getNormalizedAlias().replace(" ", "");
            if (compact.length() < 2) {
                continue;
            }
            insert(compact, alias);
            count++;
        }
        this.patternCount = count;
        buildFailureLinks();
    }

    public static AhoCorasickAliasMatcher build(List<AssetAliasEntity> aliases) {
        return new AhoCorasickAliasMatcher(aliases != null ? aliases : List.of());
    }

    public boolean isEmpty() {
        return patternCount == 0;
    }

    /** 扫描任意长度的规范化查询串，返回所有命中的品牌别名实体（去重保序）。 */
    public List<AssetAliasEntity> matchAll(String normalizedQuery) {
        if (patternCount == 0 || normalizedQuery == null || normalizedQuery.isBlank()) {
            return List.of();
        }
        String compact = normalizedQuery.replace(" ", "");
        Set<AssetAliasEntity> matched = new LinkedHashSet<>();
        TrieNode curr = root;
        for (int i = 0; i < compact.length(); i++) {
            char ch = compact.charAt(i);
            while (curr != root && !curr.next.containsKey(ch)) {
                curr = curr.fail;
            }
            curr = curr.next.getOrDefault(ch, root);
            if (!curr.outputs.isEmpty()) {
                matched.addAll(curr.outputs);
            }
        }
        return new ArrayList<>(matched);
    }

    private void insert(String pattern, AssetAliasEntity alias) {
        TrieNode curr = root;
        for (int i = 0; i < pattern.length(); i++) {
            curr = curr.next.computeIfAbsent(pattern.charAt(i), c -> new TrieNode());
        }
        curr.outputs.add(alias);
    }

    private void buildFailureLinks() {
        Queue<TrieNode> queue = new ArrayDeque<>();
        root.fail = root;
        for (TrieNode child : root.next.values()) {
            child.fail = root;
            queue.add(child);
        }
        while (!queue.isEmpty()) {
            TrieNode current = queue.poll();
            for (Map.Entry<Character, TrieNode> entry : current.next.entrySet()) {
                char ch = entry.getKey();
                TrieNode child = entry.getValue();
                TrieNode f = current.fail;
                while (f != root && !f.next.containsKey(ch)) {
                    f = f.fail;
                }
                child.fail = f.next.getOrDefault(ch, root);
                if (!child.fail.outputs.isEmpty()) {
                    child.outputs.addAll(child.fail.outputs);
                }
                queue.add(child);
            }
        }
    }
}
