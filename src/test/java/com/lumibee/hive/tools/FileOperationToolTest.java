package com.lumibee.hive.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class FileOperationToolTest {

    private final FileOperationTool tool = new FileOperationTool();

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
