package com.lumibee.hive.rag;

import org.springframework.ai.document.Document;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Markdown 结构化语义切分器：
 * 1. 按一级/二级/三级标题拆分为语义章节，保留标题层级面包屑上下文
 * 2. 保护围栏代码块（``` / ~~~）完整性，避免从代码块中间截断导致语义破碎
 * 3. 支持单层切分与 Parent-Child（小块向量检索、大块上下文召回）双层切分
 */
@Component
public class MarkdownSectionSplitter {

    private static final int DEFAULT_MAX_CHARS = 1000;
    private static final int DEFAULT_OVERLAP_CHARS = 120;
    private static final int DEFAULT_PARENT_MAX_CHARS = 1800;
    private static final int DEFAULT_PARENT_OVERLAP_CHARS = 160;
    private static final int DEFAULT_CHILD_MAX_CHARS = 450;
    private static final int DEFAULT_CHILD_OVERLAP_CHARS = 90;
    private static final Pattern HEADING_PATTERN = Pattern.compile("^(#{1,4})\\s+(.+?)\\s*$");
    private static final Pattern FRONTMATTER_PATTERN = Pattern.compile("^---\\r?\\n[\\s\\S]*?\\r?\\n---\\r?\\n?");

    public record ParentChunk(
            String parentKey,
            String sectionTitle,
            Integer pageNumber,
            int chunkOrder,
            String content) {
    }

    public record ParentChildResult(
            List<ParentChunk> parents,
            List<Document> childDocuments) {
    }

    public record PageSectionInput(int pageNumber, String text) {
    }

    public List<Document> split(String sourceName, String markdownContent, Map<String, Object> baseMetadata) {
        return split(sourceName, markdownContent, baseMetadata, DEFAULT_MAX_CHARS, DEFAULT_OVERLAP_CHARS);
    }

    public ParentChildResult splitParentChild(
            String sourceName,
            String markdownContent,
            Map<String, Object> baseMetadata,
            String keyPrefix) {
        return splitParentChild(
                sourceName,
                markdownContent,
                baseMetadata,
                keyPrefix,
                DEFAULT_PARENT_MAX_CHARS,
                DEFAULT_PARENT_OVERLAP_CHARS,
                DEFAULT_CHILD_MAX_CHARS,
                DEFAULT_CHILD_OVERLAP_CHARS);
    }

    public ParentChildResult splitParentChild(
            String sourceName,
            String markdownContent,
            Map<String, Object> baseMetadata,
            String keyPrefix,
            int parentMaxChars,
            int parentOverlapChars,
            int childMaxChars,
            int childOverlapChars) {

        if (markdownContent == null || markdownContent.isBlank()) {
            return new ParentChildResult(List.of(), List.of());
        }

        String cleaned = stripFrontmatter(markdownContent).replace("\r\n", "\n").trim();
        if (cleaned.isEmpty()) {
            return new ParentChildResult(List.of(), List.of());
        }

        String safePrefix = (keyPrefix == null || keyPrefix.isBlank())
                ? UUID.randomUUID().toString().substring(0, 8)
                : keyPrefix;

        List<Section> sections = parseSections(sourceName, cleaned);
        List<ParentChunk> parents = new ArrayList<>();
        List<Document> children = new ArrayList<>();
        int parentOrder = 0;

        for (Section section : sections) {
            List<String> parentBodies = splitSectionBody(section.body(), parentMaxChars, parentOverlapChars);
            for (String parentBody : parentBodies) {
                if (parentBody.isBlank()) {
                    continue;
                }
                String parentKey = safePrefix + ":p" + parentOrder;
                String contextualParent = buildContextualChunk(sourceName, section.breadcrumb(), parentBody);
                parents.add(new ParentChunk(parentKey, section.breadcrumb(), null, parentOrder, contextualParent));
                parentOrder++;

                List<String> childPieces = splitSectionBody(parentBody, childMaxChars, childOverlapChars);
                if (childPieces.isEmpty()) {
                    childPieces = List.of(parentBody);
                }
                for (String childPiece : childPieces) {
                    if (childPiece.isBlank()) {
                        continue;
                    }
                    String contextualChild = buildContextualChunk(sourceName, section.breadcrumb(), childPiece);
                    Map<String, Object> meta = baseMetadata != null ? new HashMap<>(baseMetadata) : new HashMap<>();
                    if (section.breadcrumb() != null && !section.breadcrumb().isBlank()) {
                        meta.put("section_title", section.breadcrumb());
                    }
                    meta.put("parent_key", parentKey);
                    children.add(new Document(contextualChild, meta));
                }
            }
        }

        finalizeChunkMetadata(children);
        return new ParentChildResult(parents, children);
    }

    public ParentChildResult splitPagesParentChild(
            String sourceName,
            List<PageSectionInput> pages,
            Map<String, Object> baseMetadata,
            String keyPrefix) {
        if (pages == null || pages.isEmpty()) {
            return new ParentChildResult(List.of(), List.of());
        }
        String safePrefix = (keyPrefix == null || keyPrefix.isBlank())
                ? UUID.randomUUID().toString().substring(0, 8)
                : keyPrefix;

        List<ParentChunk> parents = new ArrayList<>();
        List<Document> children = new ArrayList<>();
        int parentOrder = 0;

        for (PageSectionInput page : pages) {
            if (page.text() == null || page.text().isBlank()) {
                continue;
            }
            String normalized = page.text().replace("\r\n", "\n").trim();
            List<Section> sections = parseSections(sourceName, normalized);
            for (Section section : sections) {
                List<String> parentBodies = splitSectionBody(
                        section.body(), DEFAULT_PARENT_MAX_CHARS, DEFAULT_PARENT_OVERLAP_CHARS);
                for (String parentBody : parentBodies) {
                    if (parentBody.isBlank()) {
                        continue;
                    }
                    String parentKey = safePrefix + ":p" + parentOrder;
                    String contextualParent = buildContextualChunk(sourceName, section.breadcrumb(), parentBody);
                    parents.add(new ParentChunk(
                            parentKey, section.breadcrumb(), page.pageNumber(), parentOrder, contextualParent));
                    parentOrder++;

                    List<String> childPieces = splitSectionBody(
                            parentBody, DEFAULT_CHILD_MAX_CHARS, DEFAULT_CHILD_OVERLAP_CHARS);
                    if (childPieces.isEmpty()) {
                        childPieces = List.of(parentBody);
                    }
                    for (String childPiece : childPieces) {
                        if (childPiece.isBlank()) {
                            continue;
                        }
                        String contextualChild = buildContextualChunk(sourceName, section.breadcrumb(), childPiece);
                        Map<String, Object> meta = baseMetadata != null ? new HashMap<>(baseMetadata) : new HashMap<>();
                        if (section.breadcrumb() != null && !section.breadcrumb().isBlank()) {
                            meta.put("section_title", section.breadcrumb());
                        }
                        meta.put("page_number", page.pageNumber());
                        meta.put("parent_key", parentKey);
                        children.add(new Document(contextualChild, meta));
                    }
                }
            }
        }

        finalizeChunkMetadata(children);
        return new ParentChildResult(parents, children);
    }

    private void finalizeChunkMetadata(List<Document> chunks) {
        int total = chunks.size();
        for (int i = 0; i < total; i++) {
            chunks.get(i).getMetadata().put("chunk_index", i);
            chunks.get(i).getMetadata().put("total_chunks", total);
        }
    }

    public List<Document> split(
            String sourceName,
            String markdownContent,
            Map<String, Object> baseMetadata,
            int maxChars,
            int overlapChars) {

        if (markdownContent == null || markdownContent.isBlank()) {
            return List.of();
        }

        String cleaned = stripFrontmatter(markdownContent).replace("\r\n", "\n").trim();
        if (cleaned.isEmpty()) {
            return List.of();
        }

        List<Section> sections = parseSections(sourceName, cleaned);
        List<Document> chunks = new ArrayList<>();

        for (Section section : sections) {
            List<String> pieces = splitSectionBody(section.body(), maxChars, overlapChars);
            for (String piece : pieces) {
                if (piece.isBlank()) {
                    continue;
                }
                String contextualText = buildContextualChunk(sourceName, section.breadcrumb(), piece);
                Map<String, Object> meta = baseMetadata != null ? new HashMap<>(baseMetadata) : new HashMap<>();
                if (section.breadcrumb() != null && !section.breadcrumb().isBlank()) {
                    meta.put("section_title", section.breadcrumb());
                }
                chunks.add(new Document(contextualText, meta));
            }
        }

        int total = chunks.size();
        for (int i = 0; i < total; i++) {
            chunks.get(i).getMetadata().put("chunk_index", i);
            chunks.get(i).getMetadata().put("total_chunks", total);
        }
        return chunks;
    }

    private String stripFrontmatter(String content) {
        Matcher matcher = FRONTMATTER_PATTERN.matcher(content);
        if (matcher.find()) {
            return content.substring(matcher.end());
        }
        return content;
    }

    private List<Section> parseSections(String sourceName, String content) {
        List<Section> sections = new ArrayList<>();
        String[] lines = content.split("\n", -1);

        String[] headingStack = new String[4];
        StringBuilder currentBody = new StringBuilder();
        String currentBreadcrumb = sourceName;
        boolean inCodeFence = false;
        String fenceDelimiter = "";

        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                String marker = trimmed.startsWith("```") ? "```" : "~~~";
                if (!inCodeFence) {
                    inCodeFence = true;
                    fenceDelimiter = marker;
                } else if (marker.equals(fenceDelimiter)) {
                    inCodeFence = false;
                    fenceDelimiter = "";
                }
                currentBody.append(line).append('\n');
                continue;
            }

            if (!inCodeFence) {
                Matcher headingMatcher = HEADING_PATTERN.matcher(line);
                if (headingMatcher.matches()) {
                    String accumulated = currentBody.toString().trim();
                    if (!accumulated.isEmpty()) {
                        sections.add(new Section(currentBreadcrumb, accumulated));
                        currentBody.setLength(0);
                    }
                    int level = headingMatcher.group(1).length();
                    String title = headingMatcher.group(2).trim();
                    headingStack[level - 1] = title;
                    for (int i = level; i < headingStack.length; i++) {
                        headingStack[i] = null;
                    }
                    currentBreadcrumb = formatBreadcrumb(sourceName, headingStack);
                    currentBody.append(line).append('\n');
                    continue;
                }
            }
            currentBody.append(line).append('\n');
        }

        String tail = currentBody.toString().trim();
        if (!tail.isEmpty()) {
            sections.add(new Section(currentBreadcrumb, tail));
        }
        return sections;
    }

    private String formatBreadcrumb(String sourceName, String[] headingStack) {
        List<String> parts = new ArrayList<>();
        if (sourceName != null && !sourceName.isBlank()) {
            parts.add(sourceName);
        }
        for (String h : headingStack) {
            if (h != null && !h.isBlank() && !h.equals(sourceName)) {
                parts.add(h);
            }
        }
        return String.join(" > ", parts);
    }

    private List<String> splitSectionBody(String body, int maxChars, int overlapChars) {
        if (body.length() <= maxChars) {
            return List.of(body);
        }

        List<String> atomicBlocks = splitPreservingCodeFences(body);
        List<String> chunks = new ArrayList<>();
        StringBuilder current = new StringBuilder();

        for (String block : atomicBlocks) {
            if (block.length() > maxChars) {
                if (!current.isEmpty()) {
                    chunks.add(current.toString().trim());
                    current.setLength(0);
                }
                chunks.addAll(hardWindowSplit(block, maxChars, overlapChars));
                continue;
            }

            if (current.length() + block.length() + 2 > maxChars && !current.isEmpty()) {
                chunks.add(current.toString().trim());
                current.setLength(0);
            }
            if (!current.isEmpty()) {
                current.append("\n\n");
            }
            current.append(block);
        }

        if (!current.isEmpty()) {
            chunks.add(current.toString().trim());
        }
        return chunks;
    }

    private List<String> splitPreservingCodeFences(String body) {
        List<String> blocks = new ArrayList<>();
        String[] lines = body.split("\n", -1);
        StringBuilder buffer = new StringBuilder();
        boolean inCodeFence = false;
        String fenceDelimiter = "";

        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                String marker = trimmed.startsWith("```") ? "```" : "~~~";
                if (!inCodeFence) {
                    inCodeFence = true;
                    fenceDelimiter = marker;
                } else if (marker.equals(fenceDelimiter)) {
                    inCodeFence = false;
                    fenceDelimiter = "";
                }
                buffer.append(line).append('\n');
                continue;
            }

            if (!inCodeFence && trimmed.isEmpty()) {
                String block = buffer.toString().trim();
                if (!block.isEmpty()) {
                    blocks.add(block);
                    buffer.setLength(0);
                }
                continue;
            }

            buffer.append(line).append('\n');
        }

        String tail = buffer.toString().trim();
        if (!tail.isEmpty()) {
            blocks.add(tail);
        }
        return blocks;
    }

    private List<String> hardWindowSplit(String text, int maxChars, int overlapChars) {
        List<String> parts = new ArrayList<>();
        int step = Math.max(200, maxChars - Math.max(0, overlapChars));
        int start = 0;
        while (start < text.length()) {
            int end = Math.min(text.length(), start + maxChars);
            if (end < text.length()) {
                int lastNewline = text.lastIndexOf('\n', end);
                if (lastNewline > start + maxChars / 2) {
                    end = lastNewline;
                }
            }
            String piece = text.substring(start, end).trim();
            if (!piece.isEmpty()) {
                parts.add(piece);
            }
            if (end >= text.length()) {
                break;
            }
            start = Math.max(start + step, end - overlapChars);
        }
        return parts;
    }

    private String buildContextualChunk(String sourceName, String breadcrumb, String body) {
        String label = (breadcrumb != null && !breadcrumb.isBlank()) ? breadcrumb : sourceName;
        if (label == null || label.isBlank()) {
            return body;
        }
        return "[文档: " + label + "]\n" + body;
    }

    private record Section(String breadcrumb, String body) {
    }
}
