package com.lumibee.hive.tools;

import com.lumibee.hive.constant.FileConstant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Comparator;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FileOperationToolTest {

    private static final Long TEST_USER_A = 999001L;
    private static final Long TEST_USER_B = 999002L;

    private final FileOperationTool tool = new FileOperationTool();

    @BeforeEach
    void setUp() {
        AgentUserContext.setCurrentUserId(TEST_USER_A);
    }

    @AfterEach
    void tearDown() throws IOException {
        AgentUserContext.clear();
        deleteDir(Paths.get(FileConstant.FILE_SAVE_DIR, "file", "u_" + TEST_USER_A));
        deleteDir(Paths.get(FileConstant.FILE_SAVE_DIR, "file", "u_" + TEST_USER_B));
    }

    private void deleteDir(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                }
            });
        }
    }

    @Test
    void writeAndReadAllowedFileShouldSucceed() {
        String fileName = "unit-test-note.md";
        String content = "# Hive Sandbox Test\nHello LumiBee!";

        String writeResult = tool.writeFile(fileName, content);
        assertTrue(writeResult.contains("File written successfully"));

        String readResult = tool.readFile(fileName);
        assertEquals(content, readResult);
    }

    @Test
    void crossUserAccessShouldBeIsolated() {
        tool.writeFile("secret.md", "user-a-secret");
        AgentUserContext.setCurrentUserId(TEST_USER_B);
        String readResult = tool.readFile("secret.md");
        assertTrue(readResult.contains("File not found"));
    }

    @Test
    void missingUserContextShouldBeDenied() {
        AgentUserContext.clear();
        String readResult = tool.readFile("unit-test-note.md");
        assertTrue(readResult.contains("Missing user context"));
    }

    @Test
    void pathTraversalAttemptShouldBeRejected() {
        String readResult = tool.readFile("../../pom.xml");
        assertTrue(readResult.contains("Error reading file"));

        String writeResult = tool.writeFile("../escape.txt", "malicious");
        assertTrue(writeResult.contains("Error writing file"));
        assertTrue(writeResult.contains("path traversal"));
    }

    @Test
    void disallowedFileExtensionShouldBeRejected() {
        String writeResult = tool.writeFile("exploit.sh", "rm -rf /");
        assertTrue(writeResult.contains("Unsupported file extension"));
    }

    @Test
    void blankFileNameShouldBeRejected() {
        String readResult = tool.readFile("   ");
        assertTrue(readResult.contains("File name must not be blank"));
    }
}
