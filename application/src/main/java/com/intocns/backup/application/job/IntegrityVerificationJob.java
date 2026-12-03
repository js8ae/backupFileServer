package com.intocns.backup.application.job;

import com.intocns.backup.domain.model.BackupArtifact;
import com.intocns.backup.domain.model.JobExecutionLog;
import com.intocns.backup.domain.model.JobExecutionStatus;
import com.intocns.backup.domain.port.ArtifactRepository;
import com.intocns.backup.domain.port.BackupStoragePort;
import com.intocns.backup.domain.port.JobExecutionLogPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 매일: 전체 artifact 파일 존재·크기 확인 (빠름, 누락 감지)
 * 일요일: 전체 SHA-256 재계산 (느림, 비트 부패 감지 — 26TB 기준 24h 이상 소요)
 */
@Component
public class IntegrityVerificationJob {

    private static final Logger log = LoggerFactory.getLogger(IntegrityVerificationJob.class);
    private static final String JOB_NAME = "IntegrityVerificationJob";
    private static final int PAGE_SIZE = 1000;

    private final ArtifactRepository artifactRepository;
    private final BackupStoragePort storagePort;
    private final JobExecutionLogPort jobExecutionLogPort;
    // 가상 스레드 스케줄러는 이전 실행 종료를 기다리지 않으므로 중첩 실행을 직접 막는다 (2026-12-02 장애)
    private final AtomicBoolean running = new AtomicBoolean();

    public IntegrityVerificationJob(ArtifactRepository artifactRepository,
                                    BackupStoragePort storagePort,
                                    JobExecutionLogPort jobExecutionLogPort) {
        this.artifactRepository = artifactRepository;
        this.storagePort = storagePort;
        this.jobExecutionLogPort = jobExecutionLogPort;
    }

    @Scheduled(cron = "0 0 3 * * *")  // 매일 새벽 3시
    public void run() {
        run(LocalDate.now().getDayOfWeek() == DayOfWeek.SUNDAY);
    }

    void run(boolean fullHash) {
        if (!running.compareAndSet(false, true)) {
            log.warn("job={} skipped: previous run still in progress", JOB_NAME);
            return;
        }
        Instant startedAt = Instant.now();
        try {
            var summary = execute(fullHash);
            jobExecutionLogPort.record(new JobExecutionLog(
                    UUID.randomUUID(), JOB_NAME, startedAt, Instant.now(),
                    JobExecutionStatus.SUCCESS, summary, null
            ));
        } catch (Exception e) {
            log.error("job={} failed msg={}", JOB_NAME, e.getMessage(), e);
            jobExecutionLogPort.record(new JobExecutionLog(
                    UUID.randomUUID(), JOB_NAME, startedAt, Instant.now(),
                    JobExecutionStatus.FAILED, null, e.getMessage()
            ));
        } finally {
            running.set(false);
        }
    }

    private Map<String, String> execute(boolean fullHash) {
        String mode = fullHash ? "sha256" : "size";
        log.info("job=IntegrityVerification start mode={}", mode);

        int verified = 0;
        int corrupted = 0;
        int missing = 0;

        UUID afterId = null;
        List<BackupArtifact> page;
        do {
            page = artifactRepository.findActivePage(afterId, PAGE_SIZE);
            for (BackupArtifact artifact : page) {
                Path path = Path.of(artifact.storagePath());
                try {
                    if (fullHash ? matchesSha256(artifact, path) : matchesSize(artifact, path)) {
                        verified++;
                    } else {
                        corrupted++;
                    }
                } catch (IOException e) {
                    log.error("job=IntegrityVerification FILE_MISSING artifact_id={} cocode={} path={} msg={}",
                            artifact.id(), artifact.hospitalId().cocode(), artifact.storagePath(), e.getMessage());
                    missing++;
                }
            }
            if (!page.isEmpty()) {
                afterId = page.getLast().id();
            }
        } while (page.size() == PAGE_SIZE);

        log.info("job=IntegrityVerification done mode={} verified={} corrupted={} missing={}",
                mode, verified, corrupted, missing);
        return Map.of(
                "mode", mode,
                "verified", String.valueOf(verified),
                "corrupted", String.valueOf(corrupted),
                "missing", String.valueOf(missing)
        );
    }

    private boolean matchesSha256(BackupArtifact artifact, Path path) throws IOException {
        String actual = storagePort.sha256(path);
        if (actual.equals(artifact.sha256())) {
            return true;
        }
        log.error("job=IntegrityVerification CORRUPTION_DETECTED artifact_id={} cocode={} path={} expected={} actual={}",
                artifact.id(), artifact.hospitalId().cocode(), artifact.storagePath(), artifact.sha256(), actual);
        return false;
    }

    private boolean matchesSize(BackupArtifact artifact, Path path) throws IOException {
        long actual = storagePort.size(path);
        if (actual == artifact.sizeBytes()) {
            return true;
        }
        log.error("job=IntegrityVerification SIZE_MISMATCH artifact_id={} cocode={} path={} expected={} actual={}",
                artifact.id(), artifact.hospitalId().cocode(), artifact.storagePath(), artifact.sizeBytes(), actual);
        return false;
    }
}
