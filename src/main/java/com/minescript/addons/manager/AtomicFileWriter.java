package com.minescript.addons.manager;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.UUID;

/**
 * Writes a complete file via a temp file in the same directory, then moves it
 * over the target. Readers therefore never observe a truncated/partial file,
 * and a failed write leaves the previous target untouched.
 */
public final class AtomicFileWriter {
    private AtomicFileWriter() {
    }

    public static void writeAtomically(Path target, byte[] bytes) throws IOException {
        Path parent = target.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp-" + UUID.randomUUID());
        try {
            Files.write(tmp, bytes);
            moveIntoPlace(tmp, target, true);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** Temp file in the target folder, for streaming downloads. Caller moves/deletes it. */
    public static Path createTempIn(Path folder) throws IOException {
        Files.createDirectories(folder);
        return Files.createTempFile(folder, ".download-", ".tmp");
    }

    public static void moveIntoPlace(Path tmp, Path target, boolean replaceExisting) throws IOException {
        try {
            if (replaceExisting) {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } else {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
            }
        } catch (AtomicMoveNotSupportedException e) {
            // Same-directory moves are atomic on most filesystems; fall back gracefully.
            if (replaceExisting) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            } else {
                Files.move(tmp, target);
            }
        }
    }
}
