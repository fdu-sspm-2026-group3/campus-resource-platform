package com.fudan.csp.didentity.infrastructure;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.Signature;
import java.util.Set;
import java.util.UUID;

/** Secrets stay outside the repository. Invalid material is never silently replaced. */
public final class SigningKeyFile {
    private SigningKeyFile() {}

    public static synchronized RSAKey load(Path location,boolean create) {
        try {
            return loadProtected(location,create);
        } catch(Exception failure) {
            // Third-party parse errors may quote input; never propagate secret-bearing messages.
            throw invalid();
        }
    }

    private static RSAKey loadProtected(Path location,boolean create) throws Exception {
        Path file=location.toAbsolutePath().normalize();
        rejectLinks(file);
        if(Files.exists(file,LinkOption.NOFOLLOW_LINKS)) return read(file);
        if(!create) throw invalid();
        Path parent=file.getParent();
        Files.createDirectories(parent,PosixFilePermissions.asFileAttribute(
                PosixFilePermissions.fromString("rwx------")));
        rejectLinks(parent);
        directoryPermissions(parent);
        Path lock=parent.resolve(file.getFileName()+".lock");
        try(var channel=FileChannel.open(lock,Set.of(StandardOpenOption.CREATE,StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS),PosixFilePermissions.asFileAttribute(
                        PosixFilePermissions.fromString("rw-------")));
            var ignored=channel.lock()) {
            if(Files.exists(file,LinkOption.NOFOLLOW_LINKS)) return read(file);
            RSAKey key=new RSAKeyGenerator(2048).keyID(UUID.randomUUID().toString())
                    .algorithm(JWSAlgorithm.RS256).keyUse(KeyUse.SIGNATURE).generate();
            Path temporary=Files.createTempFile(parent,".identity-key-",".tmp",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            try {
                Files.writeString(temporary,key.toJSONString(),StandardOpenOption.TRUNCATE_EXISTING);
                try(var output=FileChannel.open(temporary,StandardOpenOption.WRITE)) { output.force(true); }
                Files.move(temporary,file,StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(temporary);
            }
            return read(file);
        }
    }

    private static RSAKey read(Path file) throws Exception {
        rejectLinks(file);
        directoryPermissions(file.getParent());
        if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)) throw invalid();
        var permissions=Files.getPosixFilePermissions(file,LinkOption.NOFOLLOW_LINKS);
        if(!permissions.equals(PosixFilePermissions.fromString("rw-------"))
                && !permissions.equals(PosixFilePermissions.fromString("r--------"))) throw invalid();
        if(Files.size(file)>16384) throw invalid();
        RSAKey key=RSAKey.parse(Files.readString(file));
        if(!key.isPrivate() || key.size()<2048 || key.getKeyID()==null || key.getKeyID().isBlank()
                || !JWSAlgorithm.RS256.equals(key.getAlgorithm()) || !KeyUse.SIGNATURE.equals(key.getKeyUse())) {
            throw invalid();
        }
        // Check the private/public pair before serving either signing or verification requests.
        Signature signature=Signature.getInstance("SHA256withRSA");
        byte[] challenge="csp-signing-key-check".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        signature.initSign(key.toRSAPrivateKey());
        signature.update(challenge);
        byte[] proof=signature.sign();
        signature.initVerify(key.toRSAPublicKey());
        signature.update(challenge);
        if(!signature.verify(proof)) throw invalid();
        return key;
    }

    private static void directoryPermissions(Path directory) throws Exception {
        if(!Files.isDirectory(directory,LinkOption.NOFOLLOW_LINKS)
                || !Files.getPosixFilePermissions(directory,LinkOption.NOFOLLOW_LINKS)
                    .equals(PosixFilePermissions.fromString("rwx------"))) throw invalid();
    }

    private static void rejectLinks(Path file) {
        for(Path part=file;part!=null;part=part.getParent()) {
            if(Files.isSymbolicLink(part)) throw invalid();
        }
    }

    private static IllegalStateException invalid() {
        return new IllegalStateException("身份签名秘密文件缺失、不安全或无效；拒绝替换密钥");
    }
}
