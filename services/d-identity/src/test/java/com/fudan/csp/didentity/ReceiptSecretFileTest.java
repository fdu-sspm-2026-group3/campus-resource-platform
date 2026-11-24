package com.fudan.csp.didentity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import com.fudan.csp.didentity.infrastructure.ReceiptDigestProtection;
import com.fudan.csp.didentity.infrastructure.ReceiptSecretFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ReceiptSecretFileTest {
    @TempDir Path directory;
    private Path file;

    @BeforeEach
    void req_d_002_privateDirectory() throws Exception {
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        file = directory.resolve("keys/mac.key");
    }

    @Test
    void req_d_002_createIsStableAndReadonlyInspectionDoesNotModifySecret() throws Exception {
        byte[] original = ReceiptSecretFile.load(file, true);
        byte[] saved = Files.readAllBytes(file);
        assertThat(original.length).isEqualTo(32);
        assertThat(Files.getPosixFilePermissions(file)).isEqualTo(PosixFilePermissions.fromString("rw-------"));
        assertThat(Files.getPosixFilePermissions(file.getParent())).isEqualTo(PosixFilePermissions.fromString("rwx------"));
        assertThat(Arrays.equals(original, ReceiptSecretFile.load(file, true))).isTrue();
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("r--------"));
        assertThat(Arrays.equals(original, ReceiptSecretFile.load(file, false))).isTrue();
        assertThat(Arrays.equals(saved, Files.readAllBytes(file))).isTrue();
    }

    @Test
    void req_d_002_missingFileIsNotCreatedUnlessExplicitlyPermitted() {
        assertThatThrownBy(() -> ReceiptSecretFile.load(file, false)).hasMessageContaining("回执");
        assertThat(Files.exists(file)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"rw-r--r--", "rw-rw----", "rwx------"})
    void req_d_002_insecureFileIsRejectedWithoutReplacement(String mode) throws Exception {
        ReceiptSecretFile.load(file, true);
        byte[] saved = Files.readAllBytes(file);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(mode));
        assertThatThrownBy(() -> ReceiptSecretFile.load(file, true)).hasMessageContaining("回执");
        assertThat(Arrays.equals(saved, Files.readAllBytes(file))).isTrue();
    }

    @Test
    void req_d_002_malformedInputCannotAppearInExceptionOrBeOverwritten() throws Exception {
        ReceiptSecretFile.load(file, true);
        String invalid = "PRIVATE_FIXTURE_MUST_NEVER_APPEAR_IN_ERROR";
        Files.writeString(file, invalid);
        assertThatThrownBy(() -> ReceiptSecretFile.load(file, true))
                .hasMessageContaining("回执").hasMessageNotContaining(invalid).hasNoCause();
        assertThat(Files.readString(file).equals(invalid)).isTrue();
    }

    @Test
    void req_d_002_linksAndRepositoryPathsAreRejected() throws Exception {
        ReceiptSecretFile.load(file, true);
        Path link = directory.resolve("link");
        Files.createSymbolicLink(link, file.getParent());
        assertThatThrownBy(() -> ReceiptSecretFile.load(link.resolve("mac.key"), false)).hasMessageContaining("回执");
        Path linkedFile = directory.resolve("linked.key");
        Files.createSymbolicLink(linkedFile, file);
        assertThatThrownBy(() -> ReceiptSecretFile.load(linkedFile, false)).hasMessageContaining("回执");
        Files.createDirectory(directory.resolve(".git"));
        assertThatThrownBy(() -> ReceiptSecretFile.load(file, false)).hasMessageContaining("回执");
    }

    @Test
    void req_d_002_insecureParentIsNotSilentlyChmodded() throws Exception {
        ReceiptSecretFile.load(file, true);
        Files.setPosixFilePermissions(file.getParent(), PosixFilePermissions.fromString("rwxr-xr-x"));
        assertThatThrownBy(() -> ReceiptSecretFile.load(file, true)).hasMessageContaining("回执");
        assertThat(Files.getPosixFilePermissions(file.getParent()))
                .isEqualTo(PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    @Test
    void req_d_002_independentJavaProcessesCreateExactlyOneStableSecret() throws Exception {
        var children = new ArrayList<Process>();
        try {
            for (int i = 0; i < 4; i++) {
                children.add(new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin/java").toString(),
                        "-cp", System.getProperty("java.class.path"), Creator.class.getName(),
                        file.toString(), directory.resolve("public-" + i).toString()).redirectErrorStream(true).start());
            }
            String expected = null;
            for (int i = 0; i < children.size(); i++) {
                var child = children.get(i);
                assertThat(child.waitFor(15, TimeUnit.SECONDS)).as("independent key creator terminates").isTrue();
                child.getInputStream().readAllBytes();
                assertThat(child.exitValue()).isZero();
                String actual = Files.readString(directory.resolve("public-" + i));
                if (expected == null) expected = actual;
                assertThat(actual).isEqualTo(expected);
            }
            assertThat(ReceiptDigestProtection.keyFingerprint(ReceiptSecretFile.load(file, false))).isEqualTo(expected);
        } finally {
            children.stream().filter(Process::isAlive).forEach(Process::destroyForcibly);
        }
    }

    public static final class Creator {
        public static void main(String[] arguments) throws Exception {
            byte[] key = ReceiptSecretFile.load(Path.of(arguments[0]), true);
            Files.writeString(Path.of(arguments[1]), ReceiptDigestProtection.keyFingerprint(key));
        }
    }
}
