package com.fudan.csp.didentity.infrastructure;

import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Set;

/** Independent receipt secret; persisted RSA replacement must not change this material. */
public final class ReceiptSecretFile {
    private static final String PREFIX = "csp-receipt-mac-v1:";
    private ReceiptSecretFile() {}

    public static synchronized byte[] load(Path location, boolean create) {
        try {
            Path file = location.toAbsolutePath().normalize();
            rejectUnsafePath(file);
            if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return read(file);
            if (!create) throw invalid();
            Path parent = file.getParent();
            Files.createDirectories(parent, PosixFilePermissions.asFileAttribute(
                    PosixFilePermissions.fromString("rwx------")));
            privateDirectory(parent);
            Path lock = parent.resolve(file.getFileName() + ".lock");
            rejectUnsafePath(lock);
            try (var channel = FileChannel.open(lock, Set.of(StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                 var ignored = channel.lock()) {
                privateFile(lock);
                if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return read(file);
                byte[] secret = new byte[32];
                new SecureRandom().nextBytes(secret);
                Path temporary = Files.createTempFile(parent, ".receipt-key-", ".tmp",
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                try {
                    Files.writeString(temporary, PREFIX + Base64.getUrlEncoder().withoutPadding()
                            .encodeToString(secret) + "\n", StandardOpenOption.TRUNCATE_EXISTING);
                    try (var output = FileChannel.open(temporary, StandardOpenOption.WRITE)) { output.force(true); }
                    Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE);
                    try (var output = FileChannel.open(parent, StandardOpenOption.READ)) { output.force(true); }
                } finally {
                    Files.deleteIfExists(temporary);
                }
                return read(file);
            }
        } catch (Exception failure) {
            // Parse and filesystem failures must not quote secret contents.
            throw invalid();
        }
    }

    private static byte[] read(Path file) throws Exception {
        rejectUnsafePath(file);
        privateDirectory(file.getParent());
        privateFile(file);
        if (Files.size(file) > 128) throw invalid();
        String text = Files.readString(file);
        if (!text.matches(PREFIX + "[A-Za-z0-9_-]{43}\\n?")) throw invalid();
        byte[] bytes = Base64.getUrlDecoder().decode(text.substring(PREFIX.length()).strip());
        if (bytes.length != 32 || !Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
                .equals(text.substring(PREFIX.length()).strip())) throw invalid();
        return bytes;
    }

    private static void privateDirectory(Path directory) throws Exception {
        rejectUnsafePath(directory);
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                || !Files.getPosixFilePermissions(directory).equals(
                        PosixFilePermissions.fromString("rwx------"))) throw invalid();
        owned(directory);
    }

    private static void privateFile(Path file) throws Exception {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw invalid();
        var mode = Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS);
        if (!mode.equals(PosixFilePermissions.fromString("rw-------"))
                && !mode.equals(PosixFilePermissions.fromString("r--------"))) throw invalid();
        owned(file);
    }

    private static void owned(Path path) throws Exception {
        var self = path.getFileSystem().getUserPrincipalLookupService()
                .lookupPrincipalByName(System.getProperty("user.name"));
        if (!Files.getOwner(path, LinkOption.NOFOLLOW_LINKS).equals(self)) throw invalid();
    }

    private static void rejectUnsafePath(Path path) {
        for (Path part = path; part != null; part = part.getParent()) {
            if (Files.isSymbolicLink(part) || Files.exists(part.resolve(".git"), LinkOption.NOFOLLOW_LINKS)) {
                throw invalid();
            }
        }
    }

    private static IllegalStateException invalid() {
        return new IllegalStateException("回执秘密文件缺失、不安全或无效；拒绝替换秘密");
    }
}
