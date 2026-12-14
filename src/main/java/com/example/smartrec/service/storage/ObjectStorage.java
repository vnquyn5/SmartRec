package com.example.smartrec.service.storage;

import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;
import java.util.UUID;

public interface ObjectStorage {
    record Location(String alias, String provider, String bucket) {}

    // The revision is an opaque provider identity, independent of the content hash.
    record Metadata(long size, String contentType, String revision, UUID migrationRunId) {}

    Location location();

    boolean available() throws IOException;

    Optional<Metadata> stat(String key) throws IOException;

    // A non-null revision must be enforced by the provider on the read.
    InputStream open(String key, String revision) throws IOException;

    // Implementations must atomically reject an existing key, including at multipart commit,
    // and attach the run ID to the published object. Failed uploads must not publish partial data.
    default void create(String key, InputStream data, long size, String contentType, UUID runId) throws IOException {
        throw new Failure("CREATE_UNSUPPORTED", false);
    }

    // Enable only for a configured sandbox where the read revision can be enforced
    // and storage writers are controlled throughout cutover and rollback.
    default boolean supportsCutover() {
        return false;
    }

    String signGet(String key, int ttlSeconds, boolean worker) throws IOException;

    void delete(String key) throws IOException;

    final class Failure extends IOException {
        private final String code;
        private final boolean retryable;

        public Failure(String code, boolean retryable) {
            super(code);
            this.code = code;
            this.retryable = retryable;
        }

        public String code() { return code; }
        public boolean retryable() { return retryable; }
    }
}
