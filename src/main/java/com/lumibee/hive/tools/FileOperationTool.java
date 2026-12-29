package com.lumibee.hive.tools;

import cn.hutool.core.io.FileUtil;
import com.lumibee.hive.constant.FileConstant;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 按用户隔离的受限沙箱文件读写工具。
 */
public class FileOperationTool {

    private static final Set<String> ALLOWED_EXTENSIONS = Set.of(".txt", ".md", ".json", ".csv", ".log");
    private static final int MAX_CONTENT_LENGTH = 200_000;
    private static final long MAX_READ_BYTES = 512_000L;
    private static final int MAX_FILES_PER_USER = 50;

    private final Path baseDir = Paths.get(FileConstant.FILE_SAVE_DIR, "file").toAbsolutePath().normalize();

    private Path resolveUserFile(String fileName) {
        Long userId = AgentUserContext.getCurrentUserId();
        Path userDir = ToolSecurityUtil.resolveUserSandboxDir(baseDir, userId);
        return ToolSecurityUtil.resolveSafeChildPath(userDir, fileName, ALLOWED_EXTENSIONS);
    }

    @Tool(description = "Read content from a text/markdown/json/csv file in the user's isolated sandbox workspace")
    public String readFile(@ToolParam(description = "Relative file name inside the sandbox") String fileName) {
        try {
            Path target = resolveUserFile(fileName);
            if (!Files.exists(target)) {
                return "File not found: " + fileName;
            }
            if (Files.size(target) > MAX_READ_BYTES) {
                return "Error reading file: file exceeds maximum allowed size";
            }
            return FileUtil.readUtf8String(target.toFile());
        } catch (Exception e) {
            return "Error reading file: " + e.getMessage();
        }
    }

    @Tool(description = "Write content to a text/markdown/json/csv file in the user's isolated sandbox workspace")
    public String writeFile(
            @ToolParam(description = "Relative file name inside the sandbox") String fileName,
            @ToolParam(description = "Content to write") String content) {
        try {
            if (content != null && content.length() > MAX_CONTENT_LENGTH) {
                return "Error writing file: content exceeds maximum allowed length";
            }
            Path target = resolveUserFile(fileName);
            Path userDir = target.getParent();
            if (userDir != null && Files.exists(userDir) && !Files.exists(target)) {
                try (Stream<Path> files = Files.list(userDir)) {
                    if (files.count() >= MAX_FILES_PER_USER) {
                        return "Error writing file: sandbox file quota exceeded";
                    }
                }
            }
            FileUtil.mkParentDirs(target.toFile());
            FileUtil.writeUtf8String(content == null ? "" : content, target.toFile());
            return "File written successfully: " + target.getFileName();
        } catch (Exception e) {
            return "Error writing file: " + e.getMessage();
        }
    }
}
