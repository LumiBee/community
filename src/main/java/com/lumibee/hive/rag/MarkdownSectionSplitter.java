package com.lumibee.hive.rag;

import org.commonmark.Extension;
import org.commonmark.ext.gfm.tables.TableBlock;
import org.commonmark.ext.gfm.tables.TableBody;
import org.commonmark.ext.gfm.tables.TableCell;
import org.commonmark.ext.gfm.tables.TableHead;
import org.commonmark.ext.gfm.tables.TableRow;
import org.commonmark.ext.gfm.tables.TablesExtension;
import org.commonmark.node.AbstractVisitor;
import org.commonmark.node.FencedCodeBlock;
import org.commonmark.node.Heading;
import org.commonmark.node.Node;
import org.commonmark.node.Text;
import org.commonmark.parser.Parser;
import org.springframework.ai.document.Document;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 基于 CommonMark AST 的 Markdown 结构化切片器：
 * 1. 按标题层级维护面包屑栈，PDF 跨页时标题栈延续不重置
 * 2. 表格双表示：父块保留原始 Markdown 表格，子块线性化 KV 并按表头语义打标（chunk_type=table_kv）
 * 3. 代码块按顶层括号/空行切分并补齐围栏，段落切片保留句尾重叠，硬切步进严格单调不丢字
 */
@Component
public class MarkdownSectionSplitter {

    private static final int DEFAULT_MAX_CHARS = 1000;
    private static final int DEFAULT_OVERLAP_CHARS = 120;
    private static final int DEFAULT_PARENT_MAX_CHARS = 1800;
    private static final int DEFAULT_PARENT_OVERLAP_CHARS = 160;
    private static final int DEFAULT_CHILD_MAX_CHARS = 450;
    private static final int DEFAULT_CHILD_OVERLAP_CHARS = 90;
    private static final int MAX_SECTION_TITLE_CHARS = 512;
    private static final Pattern FRONTMATTER_PATTERN = Pattern.compile("^---\\r?\\n[\\s\\S]*?\\r?\\n---\\r?\\n?");
    private static final Pattern SENTENCE_END_PATTERN = Pattern.compile("[。！？!?;；\\n]");

    private static final List<Extension> EXTENSIONS = List.of(TablesExtension.create());
    private static final Parser MD_PARSER = Parser.builder().extensions(EXTENSIONS).build();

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

    private enum BlockKind {
        TEXT,
        CODE,
        TABLE
    }

    private record AtomicBlock(BlockKind kind, String rawMarkdown, List<String> childKvLines, String tableTag) {
    }

    private record Section(String breadcrumb, List<AtomicBlock> blocks) {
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

        String[] headingStack = new String[6];
        List<Section> sections = parseSectionsAst(sourceName, cleaned, headingStack);
        List<ParentChunk> parents = new ArrayList<>();
        List<Document> children = new ArrayList<>();
        int parentOrder = 0;

        for (Section section : sections) {
            String safeBreadcrumb = truncateSectionTitle(section.breadcrumb());
            List<List<AtomicBlock>> parentGroups = groupBlocks(section.blocks(), parentMaxChars, parentOverlapChars);
            for (List<AtomicBlock> group : parentGroups) {
                String parentBody = joinBlocks(group);
                if (parentBody.isBlank()) {
                    continue;
                }
                String parentKey = safePrefix + ":p" + parentOrder;
                String contextualParent = buildContextualChunk(sourceName, safeBreadcrumb, parentBody);
                parents.add(new ParentChunk(parentKey, safeBreadcrumb, null, parentOrder, contextualParent));
                parentOrder++;

                emitChildDocumentsForGroup(
                        sourceName, safeBreadcrumb, null, parentKey, group,
                        baseMetadata, childMaxChars, childOverlapChars, children);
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
        String[] headingStack = new String[6];

        for (PageSectionInput page : pages) {
            if (page.text() == null || page.text().isBlank()) {
                continue;
            }
            String normalized = page.text().replace("\r\n", "\n").trim();
            List<Section> sections = parseSectionsAst(sourceName, normalized, headingStack);
            for (Section section : sections) {
                String safeBreadcrumb = truncateSectionTitle(section.breadcrumb());
                List<List<AtomicBlock>> parentGroups = groupBlocks(
                        section.blocks(), DEFAULT_PARENT_MAX_CHARS, DEFAULT_PARENT_OVERLAP_CHARS);
                for (List<AtomicBlock> group : parentGroups) {
                    String parentBody = joinBlocks(group);
                    if (parentBody.isBlank()) {
                        continue;
                    }
                    String parentKey = safePrefix + ":p" + parentOrder;
                    String contextualParent = buildContextualChunk(sourceName, safeBreadcrumb, parentBody);
                    parents.add(new ParentChunk(
                            parentKey, safeBreadcrumb, page.pageNumber(), parentOrder, contextualParent));
                    parentOrder++;

                    emitChildDocumentsForGroup(
                            sourceName, safeBreadcrumb, page.pageNumber(), parentKey, group,
                            baseMetadata, DEFAULT_CHILD_MAX_CHARS, DEFAULT_CHILD_OVERLAP_CHARS, children);
                }
            }
        }

        finalizeChunkMetadata(children);
        return new ParentChildResult(parents, children);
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

        String[] headingStack = new String[6];
        List<Section> sections = parseSectionsAst(sourceName, cleaned, headingStack);
        List<Document> chunks = new ArrayList<>();

        for (Section section : sections) {
            String safeBreadcrumb = truncateSectionTitle(section.breadcrumb());
            emitChildDocumentsForGroup(
                    sourceName, safeBreadcrumb, null, null, section.blocks(),
                    baseMetadata, maxChars, overlapChars, chunks);
        }

        finalizeChunkMetadata(chunks);
        return chunks;
    }

    private void emitChildDocumentsForGroup(
            String sourceName,
            String breadcrumb,
            Integer pageNumber,
            String parentKey,
            List<AtomicBlock> blocks,
            Map<String, Object> baseMetadata,
            int maxChars,
            int overlapChars,
            List<Document> target) {

        StringBuilder textBuffer = new StringBuilder();
        Runnable flushTextBuffer = () -> {
            if (textBuffer.isEmpty()) {
                return;
            }
            String flushed = textBuffer.toString().trim();
            textBuffer.setLength(0);
            for (String piece : splitTextWithOverlap(flushed, maxChars, overlapChars)) {
                if (!piece.isBlank()) {
                    target.add(createChildDoc(sourceName, breadcrumb, pageNumber, parentKey, baseMetadata, piece, null));
                }
            }
        };

        for (AtomicBlock block : blocks) {
            if (block.kind() == BlockKind.TABLE && block.childKvLines() != null && !block.childKvLines().isEmpty()) {
                flushTextBuffer.run();
                List<String> tableChunks = packTableKvLines(block.tableTag(), block.childKvLines(), maxChars);
                for (String tc : tableChunks) {
                    target.add(createChildDoc(
                            sourceName, breadcrumb, pageNumber, parentKey, baseMetadata, tc, "table_kv"));
                }
                continue;
            }
            if (block.kind() == BlockKind.CODE) {
                String rawCode = block.rawMarkdown();
                if (rawCode.length() <= maxChars && textBuffer.length() + rawCode.length() + 2 <= maxChars) {
                    if (!textBuffer.isEmpty() && !textBuffer.toString().endsWith("\n\n")) {
                        textBuffer.append("\n\n");
                    }
                    textBuffer.append(rawCode);
                    continue;
                }
                flushTextBuffer.run();
                for (String codePiece : splitFencedCodeBlock(rawCode, maxChars)) {
                    target.add(createChildDoc(
                            sourceName, breadcrumb, pageNumber, parentKey, baseMetadata, codePiece, "code"));
                }
                continue;
            }
            String raw = block.rawMarkdown();
            if (raw == null || raw.isBlank()) {
                continue;
            }
            if (!textBuffer.isEmpty() && textBuffer.length() + raw.length() + 2 > maxChars) {
                String current = textBuffer.toString().trim();
                target.add(createChildDoc(sourceName, breadcrumb, pageNumber, parentKey, baseMetadata, current, null));
                String tailOverlap = extractSentenceTail(current, overlapChars);
                textBuffer.setLength(0);
                if (!tailOverlap.isEmpty() && tailOverlap.length() + raw.length() + 2 <= maxChars) {
                    textBuffer.append(tailOverlap).append("\n\n");
                }
            }
            if (!textBuffer.isEmpty() && !textBuffer.toString().endsWith("\n\n")) {
                textBuffer.append("\n\n");
            }
            textBuffer.append(raw);
        }
        flushTextBuffer.run();
    }

    private Document createChildDoc(
            String sourceName,
            String breadcrumb,
            Integer pageNumber,
            String parentKey,
            Map<String, Object> baseMetadata,
            String body,
            String chunkType) {
        String contextualText = buildContextualChunk(sourceName, breadcrumb, body);
        Map<String, Object> meta = baseMetadata != null ? new HashMap<>(baseMetadata) : new HashMap<>();
        if (breadcrumb != null && !breadcrumb.isBlank()) {
            meta.put("section_title", breadcrumb);
        }
        if (pageNumber != null) {
            meta.put("page_number", pageNumber);
        }
        if (parentKey != null && !parentKey.isBlank()) {
            meta.put("parent_key", parentKey);
        }
        if (chunkType != null) {
            meta.put("chunk_type", chunkType);
        }
        return new Document(contextualText, meta);
    }

    private List<Section> parseSectionsAst(String sourceName, String content, String[] headingStack) {
        Node document = MD_PARSER.parse(content);
        String[] lines = content.split("\n", -1);
        List<Section> sections = new ArrayList<>();
        List<AtomicBlock> currentBlocks = new ArrayList<>();
        String currentBreadcrumb = formatBreadcrumb(sourceName, headingStack);

        Node child = document.getFirstChild();
        while (child != null) {
            if (child instanceof Heading heading) {
                if (!currentBlocks.isEmpty()) {
                    sections.add(new Section(currentBreadcrumb, currentBlocks));
                    currentBlocks = new ArrayList<>();
                }
                int level = Math.max(1, Math.min(headingStack.length, heading.getLevel()));
                String title = extractPlainText(heading).trim();
                headingStack[level - 1] = title;
                for (int i = level; i < headingStack.length; i++) {
                    headingStack[i] = null;
                }
                currentBreadcrumb = formatBreadcrumb(sourceName, headingStack);
                currentBlocks.add(new AtomicBlock(BlockKind.TEXT, "#".repeat(level) + " " + title, null, null));
            } else if (child instanceof FencedCodeBlock codeBlock) {
                String info = codeBlock.getInfo() != null ? codeBlock.getInfo().trim() : "";
                String fence = codeBlock.getFenceChar() != 0
                        ? String.valueOf(codeBlock.getFenceChar()).repeat(Math.max(3, codeBlock.getFenceLength()))
                        : "```";
                String literal = codeBlock.getLiteral() != null ? codeBlock.getLiteral() : "";
                if (literal.endsWith("\n")) {
                    literal = literal.substring(0, literal.length() - 1);
                }
                String md = fence + info + "\n" + literal + "\n" + fence;
                currentBlocks.add(new AtomicBlock(BlockKind.CODE, md, null, null));
            } else if (child instanceof TableBlock tableBlock) {
                TableRepresentation tableRep = convertTableBlock(tableBlock);
                currentBlocks.add(new AtomicBlock(
                        BlockKind.TABLE, tableRep.rawMarkdown(), tableRep.kvLines(), tableRep.tableTag()));
            } else {
                String raw = extractNodeTextFallback(child, lines);
                if (!raw.isBlank()) {
                    currentBlocks.add(new AtomicBlock(BlockKind.TEXT, raw, null, null));
                }
            }
            child = child.getNext();
        }

        if (!currentBlocks.isEmpty()) {
            sections.add(new Section(currentBreadcrumb, currentBlocks));
        }
        return sections;
    }

    private record TableRepresentation(String rawMarkdown, List<String> kvLines, String tableTag) {
    }

    private TableRepresentation convertTableBlock(TableBlock table) {
        List<String> headers = new ArrayList<>();
        List<List<String>> rows = new ArrayList<>();

        Node section = table.getFirstChild();
        while (section != null) {
            if (section instanceof TableHead head) {
                Node rowNode = head.getFirstChild();
                if (rowNode instanceof TableRow tr) {
                    headers = readRowCells(tr);
                }
            } else if (section instanceof TableBody body) {
                Node rowNode = body.getFirstChild();
                while (rowNode != null) {
                    if (rowNode instanceof TableRow tr) {
                        rows.add(readRowCells(tr));
                    }
                    rowNode = rowNode.getNext();
                }
            }
            section = section.getNext();
        }

        StringBuilder raw = new StringBuilder();
        if (!headers.isEmpty()) {
            raw.append("| ").append(String.join(" | ", headers)).append(" |\n");
            raw.append("|");
            for (int i = 0; i < headers.size(); i++) {
                raw.append(" --- |");
            }
            raw.append("\n");
        }
        for (List<String> row : rows) {
            raw.append("| ").append(String.join(" | ", row)).append(" |\n");
        }

        String tableTag = classifyTableTag(headers);
        List<String> kvLines = new ArrayList<>();
        String[] carried = new String[headers.size()];
        for (List<String> row : rows) {
            List<String> pairs = new ArrayList<>();
            int cols = Math.max(headers.size(), row.size());
            for (int i = 0; i < cols; i++) {
                String header = i < headers.size() && !headers.get(i).isBlank() ? headers.get(i) : "列" + (i + 1);
                String val = i < row.size() ? row.get(i).trim() : "";
                if (i == 0 && val.isEmpty() && i < carried.length && carried[i] != null) {
                    val = carried[i];
                } else if (i == 0 && i < carried.length && !val.isEmpty()) {
                    carried[i] = val;
                }
                if (!val.isEmpty()) {
                    pairs.add(header + "=" + val);
                }
            }
            if (!pairs.isEmpty()) {
                kvLines.add(String.join("; ", pairs));
            }
        }
        return new TableRepresentation(raw.toString().trim(), kvLines, tableTag);
    }

    private String classifyTableTag(List<String> headers) {
        String joined = String.join(" ", headers).toLowerCase(Locale.ROOT);
        if (joined.contains("bit") || joined.contains("位域") || joined.contains("寄存器")
                || joined.contains("register") || joined.contains("offset") || joined.contains("偏移")) {
            return "[寄存器位域]";
        }
        if (joined.contains("错误码") || joined.contains("异常码") || joined.contains("error")
                || joined.contains("reason code") || joined.contains("返回码") || joined.contains("状态码")) {
            return "[错误码表]";
        }
        if (joined.contains("字节") || joined.contains("byte") || joined.contains("字段")
                || joined.contains("crc") || joined.contains("帧") || joined.contains("header")) {
            return "[帧格式表]";
        }
        return "[结构化参数表]";
    }

    private List<String> readRowCells(TableRow row) {
        List<String> cells = new ArrayList<>();
        Node cell = row.getFirstChild();
        while (cell != null) {
            if (cell instanceof TableCell) {
                cells.add(extractPlainText(cell).replaceAll("\\s+", " ").trim());
            }
            cell = cell.getNext();
        }
        return cells;
    }

    private List<String> packTableKvLines(String tableTag, List<String> kvLines, int maxChars) {
        List<String> chunks = new ArrayList<>();
        String header = (tableTag != null ? tableTag : "[结构化参数表]") + "\n";
        StringBuilder current = new StringBuilder(header);
        for (String line : kvLines) {
            if (current.length() > header.length() && current.length() + line.length() + 1 > maxChars) {
                chunks.add(current.toString().trim());
                current = new StringBuilder(header);
            }
            current.append(line).append('\n');
        }
        if (current.length() > header.length()) {
            chunks.add(current.toString().trim());
        }
        return chunks;
    }

    private List<String> splitFencedCodeBlock(String fencedMarkdown, int maxChars) {
        if (fencedMarkdown.length() <= maxChars) {
            return List.of(fencedMarkdown);
        }
        String[] lines = fencedMarkdown.split("\n", -1);
        if (lines.length <= 2) {
            return hardWindowSplit(fencedMarkdown, maxChars, 60);
        }
        String openFence = lines[0];
        String closeFence = lines[lines.length - 1].trim().startsWith("```") || lines[lines.length - 1].trim().startsWith("~~~")
                ? lines[lines.length - 1]
                : "```";
        int bodyEnd = lines[lines.length - 1].equals(closeFence) ? lines.length - 1 : lines.length;
        int overhead = openFence.length() + closeFence.length() + 2;
        int bodyBudget = Math.max(180, maxChars - overhead);

        List<String> result = new ArrayList<>();
        StringBuilder buf = new StringBuilder();
        int braceDepth = 0;
        for (int i = 1; i < bodyEnd; i++) {
            String line = lines[i];
            if (buf.length() > 0 && buf.length() + line.length() + 1 > bodyBudget) {
                result.add(openFence + "\n" + buf.toString().stripTrailing() + "\n" + closeFence);
                buf.setLength(0);
            }
            buf.append(line).append('\n');
            braceDepth += countChar(line, '{') - countChar(line, '}');
            if (braceDepth == 0 && line.trim().isEmpty() && buf.length() >= bodyBudget * 0.65) {
                result.add(openFence + "\n" + buf.toString().stripTrailing() + "\n" + closeFence);
                buf.setLength(0);
            }
        }
        if (!buf.isEmpty()) {
            result.add(openFence + "\n" + buf.toString().stripTrailing() + "\n" + closeFence);
        }
        return result;
    }

    private int countChar(String s, char target) {
        int count = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == target) {
                count++;
            }
        }
        return count;
    }

    private List<List<AtomicBlock>> groupBlocks(List<AtomicBlock> blocks, int maxChars, int overlapChars) {
        List<List<AtomicBlock>> groups = new ArrayList<>();
        List<AtomicBlock> current = new ArrayList<>();
        int currentLen = 0;

        for (AtomicBlock block : blocks) {
            int len = block.rawMarkdown() != null ? block.rawMarkdown().length() : 0;
            if (len > maxChars) {
                if (!current.isEmpty()) {
                    groups.add(current);
                    current = new ArrayList<>();
                    currentLen = 0;
                }
                List<String> pieces = block.kind() == BlockKind.CODE
                        ? splitFencedCodeBlock(block.rawMarkdown(), maxChars)
                        : hardWindowSplit(block.rawMarkdown(), maxChars, overlapChars);
                for (String piece : pieces) {
                    groups.add(List.of(new AtomicBlock(block.kind(), piece, block.childKvLines(), block.tableTag())));
                }
                continue;
            }
            if (!current.isEmpty() && currentLen + len + 2 > maxChars) {
                groups.add(current);
                current = new ArrayList<>();
                currentLen = 0;
            }
            current.add(block);
            currentLen += len + 2;
        }
        if (!current.isEmpty()) {
            groups.add(current);
        }
        return groups;
    }

    private String joinBlocks(List<AtomicBlock> blocks) {
        StringBuilder sb = new StringBuilder();
        for (AtomicBlock b : blocks) {
            if (b.rawMarkdown() == null || b.rawMarkdown().isBlank()) {
                continue;
            }
            if (!sb.isEmpty()) {
                sb.append("\n\n");
            }
            sb.append(b.rawMarkdown());
        }
        return sb.toString().trim();
    }

    private List<String> splitTextWithOverlap(String text, int maxChars, int overlapChars) {
        if (text.length() <= maxChars) {
            return List.of(text);
        }
        return hardWindowSplit(text, maxChars, overlapChars);
    }

    List<String> hardWindowSplit(String text, int maxChars, int overlapChars) {
        List<String> parts = new ArrayList<>();
        int safeMax = Math.max(80, maxChars);
        int safeOverlap = Math.max(0, Math.min(overlapChars, safeMax / 2));
        int start = 0;
        while (start < text.length()) {
            int end = Math.min(text.length(), start + safeMax);
            if (end < text.length()) {
                int breakPos = findBestBreak(text, start, end);
                if (breakPos > start + safeMax / 2) {
                    end = breakPos;
                }
            }
            String piece = text.substring(start, end).trim();
            if (!piece.isEmpty()) {
                parts.add(piece);
            }
            if (end >= text.length()) {
                break;
            }
            // 严格保证 nextStart <= end，杜绝 overlap 步进大于切片长度造成字符丢失
            int nextStart = Math.max(start + 1, end - safeOverlap);
            start = nextStart;
        }
        return parts;
    }

    private int findBestBreak(String text, int start, int end) {
        int lastNewline = text.lastIndexOf('\n', end);
        if (lastNewline > start + (end - start) / 2) {
            return lastNewline;
        }
        for (int i = end - 1; i > start + (end - start) / 2; i--) {
            char c = text.charAt(i);
            if (c == '。' || c == '！' || c == '？' || c == '；' || c == ';' || c == '.' || c == '!' || c == '?') {
                return i + 1;
            }
        }
        return end;
    }

    private String extractSentenceTail(String text, int overlapChars) {
        if (text == null || text.isEmpty() || overlapChars <= 0) {
            return "";
        }
        if (text.length() <= overlapChars) {
            return text;
        }
        String candidate = text.substring(text.length() - overlapChars);
        Matcher m = SENTENCE_END_PATTERN.matcher(candidate);
        if (m.find() && m.end() < candidate.length() - 10) {
            return candidate.substring(m.end()).trim();
        }
        return candidate.trim();
    }

    private String extractPlainText(Node node) {
        StringBuilder sb = new StringBuilder();
        node.accept(new AbstractVisitor() {
            @Override
            public void visit(Text text) {
                sb.append(text.getLiteral());
            }

            @Override
            public void visit(org.commonmark.node.Code code) {
                sb.append('`').append(code.getLiteral()).append('`');
            }
        });
        return sb.toString();
    }

    private String extractNodeTextFallback(Node node, String[] lines) {
        StringBuilder sb = new StringBuilder();
        node.accept(new AbstractVisitor() {
            @Override
            public void visit(Text text) {
                sb.append(text.getLiteral());
            }

            @Override
            public void visit(org.commonmark.node.Code code) {
                sb.append('`').append(code.getLiteral()).append('`');
            }

            @Override
            public void visit(org.commonmark.node.SoftLineBreak softLineBreak) {
                sb.append('\n');
            }

            @Override
            public void visit(org.commonmark.node.HardLineBreak hardLineBreak) {
                sb.append('\n');
            }

            @Override
            public void visit(org.commonmark.node.Paragraph paragraph) {
                visitChildren(paragraph);
                sb.append("\n\n");
            }

            @Override
            public void visit(org.commonmark.node.ListItem listItem) {
                sb.append("- ");
                visitChildren(listItem);
                if (sb.length() == 0 || sb.charAt(sb.length() - 1) != '\n') {
                    sb.append('\n');
                }
            }
        });
        return sb.toString().trim();
    }

    private void finalizeChunkMetadata(List<Document> chunks) {
        int total = chunks.size();
        for (int i = 0; i < total; i++) {
            chunks.get(i).getMetadata().put("chunk_index", i);
            chunks.get(i).getMetadata().put("total_chunks", total);
        }
    }

    private String stripFrontmatter(String content) {
        Matcher matcher = FRONTMATTER_PATTERN.matcher(content);
        if (matcher.find()) {
            return content.substring(matcher.end());
        }
        return content;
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

    private String truncateSectionTitle(String breadcrumb) {
        if (breadcrumb == null || breadcrumb.length() <= MAX_SECTION_TITLE_CHARS) {
            return breadcrumb;
        }
        return breadcrumb.substring(0, MAX_SECTION_TITLE_CHARS - 3) + "...";
    }

    private String buildContextualChunk(String sourceName, String breadcrumb, String body) {
        String label = (breadcrumb != null && !breadcrumb.isBlank()) ? breadcrumb : sourceName;
        if (label == null || label.isBlank()) {
            return body;
        }
        return "[文档: " + label + "]\n" + body;
    }
}
