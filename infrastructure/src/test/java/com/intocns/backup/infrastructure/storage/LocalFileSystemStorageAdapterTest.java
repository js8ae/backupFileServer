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
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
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

    @Test
    void 오래전_업로드한_파일도_trash_이동_시점부터_보관() throws IOException {
        Files.setLastModifiedTime(artifact, FileTime.from(Instant.parse("2020-01-01T00:00:00Z")));

        adapter.moveToTrash(artifact);
        int deleted = adapter.purgeTrash(LocalDate.now(ZoneOffset.UTC).minusDays(7));

        assertEquals(0, deleted);
        assertTrue(Files.exists(trashed), "경로 날짜(2026/12/02)·원본 mtime과 무관하게 방금 들어온 파일은 유지");
    }

    @Test
    void purgeTrash는_mtime이_cutoff_이하인_파일만_삭제하고_빈_디렉토리_정리() throws IOException {
        LocalDate cutoff = LocalDate.of(2026, 12, 1);
        Path old = root.resolve("trash/1001/file/2026/12/02/old.zip");
        Path recent = root.resolve("trash/1002/db/2020/01/01/recent.zip");
        Files.createDirectories(old.getParent());
        Files.createDirectories(recent.getParent());
        Files.writeString(old, "x");
        Files.writeString(recent, "x");
        Files.setLastModifiedTime(old, FileTime.from(Instant.parse("2026-12-01T23:59:59Z")));
        Files.setLastModifiedTime(recent, FileTime.from(Instant.parse("2026-12-02T00:00:00Z")));

        int deleted = adapter.purgeTrash(cutoff);

        assertEquals(1, deleted);
        assertFalse(Files.exists(root.resolve("trash/1001")), "빈 디렉토리 정리");
        assertTrue(Files.exists(recent));
    }
}
