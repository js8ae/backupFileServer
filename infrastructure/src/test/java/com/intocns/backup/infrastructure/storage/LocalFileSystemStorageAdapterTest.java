package com.intocns.backup.infrastructure.storage;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionSynchronizationUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LocalFileSystemStorageAdapterTest {

    @TempDir Path root;
    LocalFileSystemStorageAdapter adapter;
    Path artifact;
    Path trashed;

    @BeforeEach
    void setUp() throws IOException {
        adapter = new LocalFileSystemStorageAdapter(root.resolve("artifacts").toString(), root.resolve("trash").toString());
        artifact = root.resolve("artifacts/1001/file/2026/12/02/a.zip");
        trashed = root.resolve("trash/1001/file/2026/12/02/a.zip");
        Files.createDirectories(artifact.getParent());
        Files.writeString(artifact, "data");
    }

    @AfterEach
    void tearDown() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void 트랜잭션_밖이면_즉시_이동() throws IOException {
        adapter.moveToTrash(artifact);

        assertFalse(Files.exists(artifact));
        assertTrue(Files.exists(trashed));
    }

    @Test
    void 트랜잭션_안이면_커밋_후에만_이동() throws IOException {
        TransactionSynchronizationManager.initSynchronization();

        adapter.moveToTrash(artifact);
        assertTrue(Files.exists(artifact), "커밋 전에는 원위치 (롤백되면 그대로 남음)");

        TransactionSynchronizationUtils.triggerAfterCommit();
        assertFalse(Files.exists(artifact));
        assertTrue(Files.exists(trashed));
    }
}
