package com.fudan.csp.didentity;

import static org.assertj.core.api.Assertions.assertThat;

import com.fudan.csp.didentity.infrastructure.ReceiptSecretFile;
import com.fudan.csp.didentity.infrastructure.ReceiptDigestProtection;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReceiptSecretCommandTest {
    @TempDir Path directory;

    @Test
    void req_d_002_commandInitializesOnceAndOnlyPrintsPublicKeyId() throws Exception {
        Path file = directory.resolve("private/mac.key");
        Result created = command("init", file);
        assertThat(created.exit()).isZero();
        byte[] key = ReceiptSecretFile.load(file, false);
        assertThat(created.output().trim()).isEqualTo("RECEIPT_KEY_READY " + ReceiptDigestProtection.keyFingerprint(key));
        assertThat(Files.getPosixFilePermissions(file)).isEqualTo(PosixFilePermissions.fromString("rw-------"));
        assertThat(Files.getPosixFilePermissions(file.getParent())).isEqualTo(PosixFilePermissions.fromString("rwx------"));
        byte[] before = Files.readAllBytes(file);
        Result replay = command("init", file);
        Result inspected = command("inspect", file);
        assertThat(replay.exit()).isZero();
        assertThat(inspected.exit()).isZero();
        assertThat(replay.output()).isEqualTo(created.output());
        assertThat(inspected.output()).isEqualTo(created.output());
        assertThat(Arrays.equals(before, Files.readAllBytes(file))).isTrue();
    }

    @Test
    void req_d_002_commandRejectsBrokenExistingKeyWithoutReplacingOrQuotingIt() throws Exception {
        Path file = protectedFile("secret-invalid-material");
        Result result = command("init", file);
        assertThat(result.exit()).isEqualTo(1);
        assertThat(result.output().trim()).isEqualTo("INVALID_RECEIPT_KEY_FILE");
        assertThat(Files.readString(file).equals("secret-invalid-material")).isTrue();
    }

    @Test
    void req_d_002_commandInspectionNeverCreatesOrFixesMissingKeys() throws Exception {
        Path file = directory.resolve("absent/mac.key");
        Result result = command("inspect", file);
        assertThat(result.exit()).isEqualTo(1);
        assertThat(result.output().trim()).isEqualTo("INVALID_RECEIPT_KEY_FILE");
        assertThat(Files.exists(file)).isFalse();
    }

    private Path protectedFile(String contents) throws Exception {
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        Path file = directory.resolve("mac.key");
        Files.writeString(file, contents);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        return file;
    }

    private Result command(String mode, Path path) throws Exception {
        Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin/java").toString(),
                "-cp", System.getProperty("java.class.path"),
                "com.fudan.csp.didentity.infrastructure.ReceiptSecretCommand", mode, path.toString())
                .redirectErrorStream(true).start();
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("Key command did not finish");
        }
        return new Result(process.exitValue(), new String(process.getInputStream().readAllBytes(),
                java.nio.charset.StandardCharsets.UTF_8));
    }

    private record Result(int exit, String output) {}
}
