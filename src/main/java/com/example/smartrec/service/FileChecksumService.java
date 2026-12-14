package com.example.smartrec.service;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

public interface FileChecksumService {
    String calculateSha256(String objectKey);

    record Digest(String sha256, long size) {}

    static Digest digest(InputStream input) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
        byte[] buffer = new byte[1024 * 1024];
        long size = 0;
        int read;
        while ((read = input.read(buffer)) != -1) {
            digest.update(buffer, 0, read);
            size += read;
        }
        return new Digest(HexFormat.of().formatHex(digest.digest()), size);
    }
}
