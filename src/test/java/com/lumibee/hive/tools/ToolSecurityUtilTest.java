package com.lumibee.hive.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Set;

import org.junit.jupiter.api.Test;

class ToolSecurityUtilTest {

    @Test
    void validateExternalHttpUrlRejectsLocalAndMetadataHosts() {
        assertThrows(SecurityException.class, () -> ToolSecurityUtil.validateExternalHttpUrl("http://localhost:8090/api"));
        assertThrows(SecurityException.class, () -> ToolSecurityUtil.validateExternalHttpUrl("http://127.0.0.1:9200"));
        assertThrows(SecurityException.class, () -> ToolSecurityUtil.validateExternalHttpUrl("http://169.254.169.254/latest/meta-data"));
        assertThrows(SecurityException.class, () -> ToolSecurityUtil.validateExternalHttpUrl("file:///etc/passwd"));
    }

    @Test
    void resolveSafeChildPathRejectsTraversalAndBadExtension() {
        Path base = Paths.get("/tmp/hive-test-sandbox");
        assertThrows(SecurityException.class,
                () -> ToolSecurityUtil.resolveSafeChildPath(base, "../../etc/passwd.txt", Set.of(".txt")));
        assertThrows(IllegalArgumentException.class,
                () -> ToolSecurityUtil.resolveSafeChildPath(base, "script.sh", Set.of(".txt")));

        Path valid = ToolSecurityUtil.resolveSafeChildPath(base, "report.txt", Set.of(".txt"));
        assertEquals(base.toAbsolutePath().normalize().resolve("report.txt"), valid);
    }
}
