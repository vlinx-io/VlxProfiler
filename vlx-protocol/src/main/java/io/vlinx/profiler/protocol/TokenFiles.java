package io.vlinx.profiler.protocol;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.*;
import java.util.EnumSet;
import java.util.List;

/** Writes and reads live-session authentication token files restricted to the current OS user. */
public final class TokenFiles {
    private TokenFiles() { }

    public static Path create(Path directory, String token) throws IOException {
        Files.createDirectories(directory);
        FileAttribute<?> permission;
        if (Files.getFileStore(directory).supportsFileAttributeView("posix")) {
            permission = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
        } else if (Files.getFileStore(directory).supportsFileAttributeView("acl")) {
            final List<AclEntry> acl = List.of(AclEntry.newBuilder().setType(AclEntryType.ALLOW)
                    .setPrincipal(Files.getOwner(directory))
                    .setPermissions(EnumSet.allOf(AclEntryPermission.class)).build());
            permission = new FileAttribute<List<AclEntry>>() {
                public String name() { return "acl:acl"; }
                public List<AclEntry> value() { return acl; }
            };
        } else {
            throw new IOException("File system does not support owner-only permissions for token files");
        }
        Path file = Files.createTempFile(directory, "agent-token-", ".txt", permission);
        try {
            Files.writeString(file, token, StandardCharsets.UTF_8);
            return file;
        } catch (IOException e) {
            Files.deleteIfExists(file);
            throw e;
        }
    }

    public static String read(Path file) throws IOException {
        if (Files.size(file) > 4096) throw new IOException("Token file exceeds 4096 bytes");
        String token = Files.readString(file, StandardCharsets.UTF_8).trim();
        if (token.isEmpty() || token.indexOf(',') >= 0 || token.indexOf('\n') >= 0
                || token.indexOf('\r') >= 0) throw new IOException("Invalid token file contents");
        return token;
    }

    public static String redact(String options) {
        return options.replaceAll("(^|,)token=[^,]*", "$1token=<redacted>");
    }
}
