package com.ragkb.storage;

import com.ragkb.common.ApiException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocalFileStorageTest {

    @TempDir
    Path directory;

    private static final String DIGEST = "a".repeat(64);
    private static final byte[] CONTENT = "同一份材料".getBytes(StandardCharsets.UTF_8);

    @Test
    void deletingFailedUploadDoesNotDeleteOtherUpload() throws IOException {
        LocalFileStorage storage = new LocalFileStorage(directory.toString());
        FileStorage.StoredFile first = storage.store(DIGEST, "txt", new ByteArrayInputStream(CONTENT));
        FileStorage.StoredFile second = storage.store(DIGEST, "txt", new ByteArrayInputStream(CONTENT));

        assertThat(first.storagePath()).isNotEqualTo(second.storagePath());
        assertThat(first.size()).isEqualTo(CONTENT.length);
        storage.delete(second.storagePath());
        try (InputStream input = storage.open(first.storagePath())) {
            assertThat(input.readAllBytes()).isEqualTo(CONTENT);
        }
        assertThat(directory.resolve(second.storagePath())).doesNotExist();
    }

    @Test
    void failedCopyRemovesPartialFile() throws IOException {
        LocalFileStorage storage = new LocalFileStorage(directory.toString());
        InputStream broken = new InputStream() {
            private boolean readOnce;

            @Override
            public int read() throws IOException {
                if (readOnce) throw new IOException("读取中断");
                readOnce = true;
                return 1;
            }
        };

        assertThatThrownBy(() -> storage.store(DIGEST, "txt", broken))
                .isInstanceOf(ApiException.class);
        try (var paths = Files.walk(directory)) {
            assertThat(paths.filter(Files::isRegularFile).count()).isZero();
        }
    }

    @Test
    void existingStoragePathsRemainReadable() throws IOException {
        Path legacy = directory.resolve("2026/10/" + DIGEST + ".txt");
        Files.createDirectories(legacy.getParent());
        Files.write(legacy, CONTENT);

        LocalFileStorage storage = new LocalFileStorage(directory.toString());
        try (InputStream input = storage.open("2026/10/" + DIGEST + ".txt")) {
            assertThat(input.readAllBytes()).isEqualTo(CONTENT);
        }
    }
}
