package com.fudan.csp.didentity.infrastructure;

import java.nio.file.Path;

/** Offline provisioning only: output a public fingerprint, never the receipt secret or exception payload. */
public final class ReceiptSecretCommand {
    private ReceiptSecretCommand() {}

    public static void main(String[] args) {
        if (args.length != 2 || !(args[0].equals("init") || args[0].equals("inspect"))) {
            System.err.println("USAGE: init|inspect <private-key-file>");
            System.exit(2);
        }
        try {
            var key = ReceiptSecretFile.load(Path.of(args[1]), args[0].equals("init"));
            System.out.println("RECEIPT_KEY_READY " + ReceiptDigestProtection.keyFingerprint(key));
        } catch (Exception failure) {
            System.err.println("INVALID_RECEIPT_KEY_FILE");
            System.exit(1);
        }
    }
}
