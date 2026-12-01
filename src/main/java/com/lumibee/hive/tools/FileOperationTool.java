package com.lumibee.hive.tools;

import cn.hutool.core.io.FileUtil;
import com.lumibee.hive.constant.FileConstant;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Set;

/**
 * 受限沙箱内的文件读写工具：防止路径穿越 (Path Traversal) 与任意扩展名写入。
 */
public class FileOperationTool {

    private static final Set<String> ALLOWED_EXTENSIONS = Set.of(".txt", ".md", ".json", ".csv", ".log");
    private static final int MAX_CONTENT_LENGTH = 200_000;

    private final Path baseDir = Paths.get(FileConstant.FILE_SAVE_DIR, "file").toAbsolutePath().normalize();

    private Path resolveSafePath(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            throw new IllegalArgumentException("File name must not be blank");
        }
        String lower = fileName.toLowerCase();
        boolean extensionAllowed = ALLOWED_EXTENSIONS.stream().anyMatch(lower::endsWith);
        if (!extensionAllowed) {
            throw new IllegalArgumentException("Unsupported file extension. Allowed: " + ALLOWED_EXTENSIONS);
        }
        Path resolved = baseDir.resolve(fileName).normalize();
        if (!resolved.startsWith(baseDir)) {
            throw new SecurityException("Access denied: path traversal detected");
        }
        return resolved;
    }

    @Tool(description = "Read content from a text/markdown/json/csv file in the sandbox workspace")
    public String readFile(@ToolParam(description = "Relative file name inside the sandbox") String fileName) {
        try {
            Path target = resolveSafePath(fileName);
            if (!target.toFile().exists()) {
                return "File not found: " + fileName;
            }
            return FileUtil.readUtf8String(target.toFile());
        } catch (Exception e) {
            return "Error reading file: " + e.getMessage();
        }
    }

    @Tool(description = "Write content to a text/markdown/json/csv file in the sandbox workspace")
    public String writeFile(
            @ToolParam(description = "Relative file name inside the sandbox") String fileName,
            @ToolParam(description = "Content to write") String content) {
        try {
            if (content != null && content.length() > MAX_CONTENT_LENGTH) {
                return "Error writing file: content exceeds maximum allowed length";
            }
            Path target = resolveSafePath(fileName);
            FileUtil.mkParentDirs(target.toFile());
            FileUtil.writeUtf8String(content == null ? "" : content, target.toFile());
            return "File written successfully: " + target.getFileName();
        } catch (Exception e) {
            return "Error writing file: " + e.getMessage();
        }
    }
}
