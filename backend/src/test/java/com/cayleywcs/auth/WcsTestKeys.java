package com.cayleywcs.auth;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.util.Base64;

/** Ephemeral PEMs owned and removed by JUnit's @TempDir. */
final class WcsTestKeys {
    static final String KID = "wcs-verify";
    private WcsTestKeys() { }

    static void create(Path dir) throws Exception {
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        var pair = generator.generateKeyPair();
        Files.writeString(dir.resolve(KID + ".pub.pem"), pem("PUBLIC KEY", pair.getPublic().getEncoded()));
        Files.writeString(dir.resolve(KID + ".key.pem"), pem("PRIVATE KEY", pair.getPrivate().getEncoded()));
    }

    private static String pem(String kind, byte[] der) {
        return "-----BEGIN " + kind + "-----\n" + Base64.getMimeEncoder().encodeToString(der)
                + "\n-----END " + kind + "-----\n";
    }

    static BusinessJwtKeys rsa(Path dir, long until) {
        return BusinessJwtKeys.load("wcs", "RS256", dir.toString(), KID, until);
    }
}
