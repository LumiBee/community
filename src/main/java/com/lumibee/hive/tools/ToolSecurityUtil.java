package com.lumibee.hive.tools;

import java.net.InetAddress;
import java.net.URI;
import java.nio.file.Path;
import java.util.Set;

/**
 * AI Agent 工具安全校验辅助类：防范 SSRF（内网/回环/元数据地址探测）与路径穿越。
 */
public final class ToolSecurityUtil {

    private ToolSecurityUtil() {}

    public static URI validateExternalHttpUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("URL must not be blank");
        }
        URI uri;
        try {
            uri = URI.create(rawUrl.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid URL format");
        }

        String scheme = uri.getScheme();
        if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            throw new SecurityException("Only http and https protocols are allowed");
        }

        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("URL host is missing");
        }
        String lowerHost = host.toLowerCase();
        if ("localhost".equals(lowerHost) || lowerHost.endsWith(".local") || lowerHost.endsWith(".internal")) {
            throw new SecurityException("Access to local/internal host is denied");
        }

        try {
            InetAddress[] addresses = InetAddress.getAllByName(host);
            if (addresses.length == 0) {
                throw new IllegalArgumentException("Unable to resolve host");
            }
            for (InetAddress addr : addresses) {
                if (isPrivateOrReservedAddress(addr)) {
                    throw new SecurityException("Access to private or loopback IP address is denied");
                }
            }
        } catch (SecurityException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("Failed to resolve host: " + host);
        }

        return uri;
    }

    private static boolean isPrivateOrReservedAddress(InetAddress addr) {
        if (addr.isAnyLocalAddress()
                || addr.isLoopbackAddress()
                || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress()
                || addr.isMulticastAddress()) {
            return true;
        }
        byte[] bytes = addr.getAddress();
        if (bytes.length == 4) {
            int b0 = bytes[0] & 0xFF;
            int b1 = bytes[1] & 0xFF;
            // 100.64.0.0/10 (Carrier-grade NAT) or 169.254.0.0/16 (Cloud metadata)
            if (b0 == 100 && (b1 >= 64 && b1 <= 127)) return true;
            if (b0 == 169 && b1 == 254) return true;
            if (b0 == 0) return true;
        } else if (bytes.length == 16) {
            // IPv6 ULA fc00::/7
            int b0 = bytes[0] & 0xFF;
            if ((b0 & 0xFE) == 0xFC) return true;
        }
        return false;
    }

    public static Path resolveSafeChildPath(Path baseDir, String fileName, Set<String> allowedExtensions) {
        if (fileName == null || fileName.isBlank()) {
            throw new IllegalArgumentException("File name must not be blank");
        }
        if (allowedExtensions != null && !allowedExtensions.isEmpty()) {
            String lower = fileName.toLowerCase();
            boolean ok = allowedExtensions.stream().anyMatch(lower::endsWith);
            if (!ok) {
                throw new IllegalArgumentException("Unsupported file extension. Allowed: " + allowedExtensions);
            }
        }
        Path normalizedBase = baseDir.toAbsolutePath().normalize();
        Path resolved = normalizedBase.resolve(fileName).normalize();
        if (!resolved.startsWith(normalizedBase)) {
            throw new SecurityException("Access denied: path traversal detected");
        }
        return resolved;
    }
}
