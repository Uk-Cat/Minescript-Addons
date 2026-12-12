package com.minescript.addons.manager;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;

/**
 * Hashing helper for update detection.
 * Local files are hashed with SHA-256 (hex). The local hash is only ever compared
 * against the SHA-256 baseline recorded at install time (local-edit detection);
 * remote update checks compare Git blob SHAs from the GitHub API against Git
 * blob SHAs stored at install time. The two hash types are never compared to each other.
 */
public class FileHasher {
    private static final Logger LOGGER = LoggerFactory.getLogger("minescript-addons");

    public static String sha256(Path file) {
        if (file == null || !Files.isRegularFile(file)) return "";
        try (InputStream in = Files.newInputStream(file)) {
            return sha256(in);
        } catch (IOException e) {
            LOGGER.warn("Failed to hash {}: {}", file, e.getMessage());
            return "";
        }
    }

    private static String sha256(InputStream in) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            int len;
            while ((len = in.read(buffer)) != -1) {
                digest.update(buffer, 0, len);
            }
            return toHex(digest.digest());
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            LOGGER.warn("Failed to hash stream: {}", e.getMessage());
            return "";
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }
}
