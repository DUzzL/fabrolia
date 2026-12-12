package com.axalotl.fabrolia.common.mixin.carpet;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The optional compatibility tests inspect the same release without loading Carpet classes. */
final class AuditedCarpet {
    private static final String SHA256 = "fee2a4e4671e6eb259698990bb52aa86ff0c9add2416f842146c9b6b595a79ba";

    private AuditedCarpet() {}

    static ZipFile open() throws Exception {
        String file = System.getProperty("fabrolia.carpetArtifact");
        assumeTrue(file != null, "supply -Pfabrolia.carpetArtifact=/path/to/fabric-carpet-26.4+v261209.jar");
        Path artifact = Path.of(file);
        var digest = MessageDigest.getInstance("SHA-256");
        try (var bytes = new DigestInputStream(Files.newInputStream(artifact), digest)) {
            bytes.transferTo(OutputStream.nullOutputStream());
        }
        assertEquals(SHA256, HexFormat.of().formatHex(digest.digest()),
                "re-audit /player mutations, piercing attacks and blocking waits for a new Carpet build");
        return new ZipFile(artifact.toFile());
    }
}
