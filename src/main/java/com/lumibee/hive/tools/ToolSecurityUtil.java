package com.lumibee.hive.tools;

import okhttp3.Dns;
import okhttp3.OkHttpClient;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * AI Agent 工具安全校验辅助类：防范 DNS Rebinding SSRF 与沙箱路径穿越。
 */
public final class ToolSecurityUtil {

    private static final Dns SAFE_DNS = hostname -> {
        if (hostname == null || hostname.isBlank()) {
            throw new UnknownHostException("Empty host");
        }
        String lowerHost = hostname.toLowerCase();
        if ("localhost".equals(lowerHost) || lowerHost.endsWith(".local") || lowerHost.endsWith(".internal")) {
            throw new UnknownHostException("Access to local/internal host is denied: " + hostname);
        }
        InetAddress[] addresses = InetAddress.getAllByName(hostname);
        if (addresses.length == 0) {
            throw new UnknownHostException("Unable to resolve host: " + hostname);
        }
        List<InetAddress> safe = new ArrayList<>();
        for (InetAddress addr : addresses) {
            if (isPrivateOrReservedAddress(addr)) {
                throw new UnknownHostException("Access to private or reserved IP is denied: " + hostname);
            }
            safe.add(addr);
        }
        return safe;
    };

    private static final OkHttpClient SAFE_HTTP_CLIENT = new OkHttpClient.Builder()
            .dns(SAFE_DNS)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(Duration.ofSeconds(5))
            .readTimeout(Duration.ofSeconds(10))
            .callTimeout(Duration.ofSeconds(15))
            .build();

    private ToolSecurityUtil() {}

    public static OkHttpClient safeHttpClient() {
        return SAFE_HTTP_CLIENT;
    }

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

    static boolean isPrivateOrReservedAddress(InetAddress addr) {
        if (addr.isAnyLocalAddress()
                || addr.isLoopbackAddress()
                || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress()
                || addr.isMulticastAddress()) {
            return true;
        }
        byte[] bytes = addr.getAddress();
        if (bytes.length == 4) {
            return isPrivateOrReservedIpv4(bytes[0] & 0xFF, bytes[1] & 0xFF, bytes[2] & 0xFF);
        }
        if (bytes.length == 16) {
            int b0 = bytes[0] & 0xFF;
            int b1 = bytes[1] & 0xFF;
            // IPv6 ULA fc00::/7, 6to4 2002::/16, Teredo 2001:0000::/32
            if ((b0 & 0xFE) == 0xFC) return true;
            if (b0 == 0x20 && b1 == 0x02) return true;
            if (b0 == 0x20 && b1 == 0x01 && (bytes[2] == 0 && bytes[3] == 0)) return true;
            // IPv4-mapped IPv6 ::ffff:a.b.c.d
            boolean mapped = true;
            for (int i = 0; i < 10; i++) {
                if (bytes[i] != 0) {
                    mapped = false;
                    break;
                }
            }
            if (mapped && (bytes[10] & 0xFF) == 0xFF && (bytes[11] & 0xFF) == 0xFF) {
                return isPrivateOrReservedIpv4(bytes[12] & 0xFF, bytes[13] & 0xFF, bytes[14] & 0xFF);
            }
        }
        return false;
    }

    private static boolean isPrivateOrReservedIpv4(int b0, int b1, int b2) {
        if (b0 == 0 || b0 == 10 || b0 == 127) return true;
        if (b0 == 100 && b1 >= 64 && b1 <= 127) return true;
        if (b0 == 169 && b1 == 254) return true;
        if (b0 == 172 && b1 >= 16 && b1 <= 31) return true;
        if (b0 == 192 && b1 == 168) return true;
        if (b0 == 192 && b1 == 0 && b2 == 0) return true;
        if (b0 == 198 && (b1 == 18 || b1 == 19)) return true;
        if (b0 >= 224) return true;
        return false;
    }

    public static Path resolveUserSandboxDir(Path baseDir, Long userId) {
        if (userId == null) {
            throw new SecurityException("Missing user context for sandbox access");
        }
        return baseDir.toAbsolutePath().normalize().resolve("u_" + userId).normalize();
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
        if (Files.isSymbolicLink(resolved)) {
            throw new SecurityException("Access denied: symbolic links are not allowed");
        }
        try {
            if (Files.exists(normalizedBase) && Files.exists(resolved.getParent())) {
                Path realBase = normalizedBase.toRealPath();
                Path realParent = resolved.getParent().toRealPath();
                if (!realParent.startsWith(realBase)) {
                    throw new SecurityException("Access denied: path traversal detected");
                }
            }
        } catch (IOException e) {
            throw new SecurityException("Access denied: unable to verify sandbox path");
        }
        return resolved;
    }
}
