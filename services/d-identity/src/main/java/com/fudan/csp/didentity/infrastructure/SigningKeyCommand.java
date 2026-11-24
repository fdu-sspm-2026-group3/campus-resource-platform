package com.fudan.csp.didentity.infrastructure;

import java.nio.file.Path;

/** Offline provisioning only: output a public identifier, never the JWK or exception payload. */
public final class SigningKeyCommand {
    private SigningKeyCommand() {}

    public static void main(String[] args) {
        if (args.length != 2 || !(args[0].equals("init") || args[0].equals("inspect"))) {
            System.err.println("USAGE: init|inspect <private-key-file>");
            System.exit(2);
        }
        try {
            var key = SigningKeyFile.load(Path.of(args[1]), args[0].equals("init"));
            System.out.println("KEY_READY " + key.getKeyID());
        } catch (Exception failure) {
            System.err.println("INVALID_KEY_FILE");
            System.exit(1);
        }
    }
}
