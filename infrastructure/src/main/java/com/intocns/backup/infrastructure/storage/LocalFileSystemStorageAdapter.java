package com.intocns.backup.infrastructure.storage;

import com.intocns.backup.domain.model.BackupType;
import com.intocns.backup.domain.model.HospitalId;
import com.intocns.backup.domain.port.BackupStoragePort;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;

@Component
public class LocalFileSystemStorageAdapter implements BackupStoragePort {

    private static final Logger log = LoggerFactory.getLogger(LocalFileSystemStorageAdapter.class);

    private final Path artifactsRoot;
    private final Path trashRoot;

    public LocalFileSystemStorageAdapter(
            @Value("${backup.storage.artifacts-root}") String artifactsRoot,
            @Value("${backup.storage.trash-root}") String trashRoot) throws IOException {
        this.artifactsRoot = Path.of(artifactsRoot);
        this.trashRoot = Path.of(trashRoot);
        Files.createDirectories(this.artifactsRoot);
        Files.createDirectories(this.trashRoot);
    }

    @Override
    public Path promoteToArtifacts(
            Path incomingDataPath, HospitalId hospitalId, BackupType type, String filename) throws IOException {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        Path target = artifactsRoot
                .resolve(String.valueOf(hospitalId.cocode()))
                .resolve(type.name().toLowerCase())
                .resolve(String.valueOf(today.getYear()))
                .resolve(String.format("%02d", today.getMonthValue()))
                .resolve(String.format("%02d", today.getDayOfMonth()))
                .resolve(Instant.now().toEpochMilli() + "_" + sanitize(filename));

        Files.createDirectories(target.getParent());
        Files.move(incomingDataPath, target, StandardCopyOption.ATOMIC_MOVE);
        return target;
    }

    @Override
    public void moveToTrash(Path artifactPath) throws IOException {
        // 트랜잭션 안이면 커밋 후 이동: 롤백 시 DB는 active인데 파일만 trash로 가는 유실 방지 (2026-12-02 장애)
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    try {
                        moveToTrashNow(artifactPath);
                    } catch (IOException | RuntimeException e) {
                        // DB는 이미 purged — 파일은 artifacts에 고아로 남음 (유실 아님, 수동 정리 대상)
                        log.error("moveToTrash after commit failed, orphan left path={} msg={}", artifactPath, e.getMessage(), e);
                    }
                }
            });
            return;
        }
        moveToTrashNow(artifactPath);
    }

    private void moveToTrashNow(Path artifactPath) throws IOException {
        Path relative = artifactsRoot.relativize(artifactPath);
        Path trashTarget = trashRoot.resolve(relative);

        Files.createDirectories(trashTarget.getParent());
        try {
            Files.move(artifactPath, trashTarget, StandardCopyOption.ATOMIC_MOVE);
            // move는 mtime을 보존함 → trash 들어온 시각으로 갱신해야 purgeTrash가 보관기간을 이 시점부터 계산
            Files.setLastModifiedTime(trashTarget, FileTime.from(Instant.now()));
        } catch (NoSuchFileException e) {
            // 파일이 이미 없는 경우 — DB 정리(markPurged, subtractUsage)는 계속 진행
            log.warn("moveToTrash skipped, file not found: {}", artifactPath);
        }
    }

    @Override
    public void restoreFromTrash(Path artifactPath) throws IOException {
        Path relative = artifactsRoot.relativize(artifactPath);
        Path trashPath = trashRoot.resolve(relative);
        if (!Files.exists(trashPath)) {
            throw new NoSuchFileException(trashPath.toString());
        }
        Files.createDirectories(artifactPath.getParent());
        Files.move(trashPath, artifactPath, StandardCopyOption.ATOMIC_MOVE);
    }

    @Override
    public String sha256(Path path) throws IOException {
        MessageDigest digest = newSha256Digest();
        try (InputStream is = Files.newInputStream(path)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = is.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    @Override
    public long size(Path path) throws IOException {
        return Files.size(path);
    }

    @Override
    public int purgeTrash(LocalDate cutoff) throws IOException {
        if (!Files.exists(trashRoot)) {
            return 0;
        }

        // 경로의 날짜는 원본 업로드일이라 기준으로 쓰면 안 됨(2026-12-02 장애) — mtime = trash 이동 시각
        Instant threshold = cutoff.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        List<Path> expired;
        try (Stream<Path> found = Files.find(trashRoot, Integer.MAX_VALUE,
                (p, attrs) -> attrs.isRegularFile() && attrs.lastModifiedTime().toInstant().isBefore(threshold))) {
            expired = found.toList();
        }

        int deleted = 0;
        for (Path file : expired) {
            try {
                Files.delete(file);
                deleted++;
            } catch (IOException e) {
                log.warn("purgeTrash delete failed: {}", file);
            }
        }

        pruneEmptyDirs();
        return deleted;
    }

    private void pruneEmptyDirs() {
        try (Stream<Path> walk = Files.walk(trashRoot)) {
            walk.filter(p -> !p.equals(trashRoot) && Files.isDirectory(p))
                    .sorted(Comparator.reverseOrder())
                    .forEach(this::deleteIfEmpty);
        } catch (IOException e) {
            log.warn("purgeTrash pruneEmptyDirs failed: {}", e.getMessage());
        }
    }

    private void deleteIfEmpty(Path dir) {
        try (Stream<Path> children = Files.list(dir)) {
            if (children.findAny().isEmpty()) {
                Files.delete(dir);
            }
        } catch (IOException e) {
            log.warn("purgeTrash deleteIfEmpty failed: {}", dir);
        }
    }

    private static String sanitize(String filename) {
        // 원본 유지, 경로 구분자와 제어/서식 문자(개행·탭·NUL 등)만 치환 (JVM 이 UTF-8 locale 이어야 함 — systemd LANG 참고)
        return filename.replaceAll("[/\\\\\\p{C}]", "_");
    }

    private static MessageDigest newSha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }
}
