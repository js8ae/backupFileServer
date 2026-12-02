package com.intocns.backup.application.job;

import com.intocns.backup.domain.model.BackupArtifact;
import com.intocns.backup.domain.model.BackupType;
import com.intocns.backup.domain.model.HospitalId;
import com.intocns.backup.domain.model.JobExecutionLog;
import com.intocns.backup.domain.port.ArtifactRepository;
import com.intocns.backup.domain.port.BackupStoragePort;
import com.intocns.backup.domain.port.JobExecutionLogPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class IntegrityVerificationJobTest {

    @Mock ArtifactRepository artifactRepository;
    @Mock BackupStoragePort storagePort;
    @Mock JobExecutionLogPort jobExecutionLogPort;

    IntegrityVerificationJob job;

    @BeforeEach
    void setUp() {
        job = new IntegrityVerificationJob(artifactRepository, storagePort, jobExecutionLogPort);
    }

    @Test
    void sizeMode_pagesThroughAll_andCountsMismatchAndMissing() throws Exception {
        List<BackupArtifact> page1 = IntStream.range(0, 1000).mapToObj(i -> artifact("/a/" + i)).toList();
        BackupArtifact mismatched = artifact("/b/mismatch");
        BackupArtifact missing = artifact("/b/missing");
        given(artifactRepository.findActivePage(null, 1000)).willReturn(page1);
        given(artifactRepository.findActivePage(page1.getLast().id(), 1000)).willReturn(List.of(mismatched, missing));
        given(storagePort.size(any())).willReturn(100L);
        given(storagePort.size(Path.of("/b/mismatch"))).willReturn(99L);
        given(storagePort.size(Path.of("/b/missing"))).willThrow(new NoSuchFileException("/b/missing"));

        job.run(false);

        verify(storagePort, never()).sha256(any());
        assertEquals(Map.of("mode", "size", "verified", "1000", "corrupted", "1", "missing", "1"), recordedSummary());
    }

    @Test
    void hashMode_comparesSha256() throws Exception {
        BackupArtifact ok = artifact("/a/ok");
        BackupArtifact bad = artifact("/a/bad");
        given(artifactRepository.findActivePage(null, 1000)).willReturn(List.of(ok, bad));
        given(storagePort.sha256(Path.of("/a/ok"))).willReturn("abc");
        given(storagePort.sha256(Path.of("/a/bad"))).willReturn("zzz");

        job.run(true);

        verify(storagePort, never()).size(any());
        assertEquals(Map.of("mode", "sha256", "verified", "1", "corrupted", "1", "missing", "0"), recordedSummary());
    }

    @Test
    void overlappingRun_isSkipped() {
        given(artifactRepository.findActivePage(null, 1000)).willAnswer(inv -> {
            job.run(false);  // 실행 중 재진입 → 건너뛰어야 함
            return List.of();
        });

        job.run(false);

        verify(artifactRepository, times(1)).findActivePage(any(), anyInt());
        verify(jobExecutionLogPort, times(1)).record(any());
    }

    private Map<String, String> recordedSummary() {
        ArgumentCaptor<JobExecutionLog> captor = ArgumentCaptor.forClass(JobExecutionLog.class);
        verify(jobExecutionLogPort).record(captor.capture());
        return captor.getValue().summary();
    }

    private static BackupArtifact artifact(String path) {
        return new BackupArtifact(UUID.randomUUID(), new HospitalId(1001L), BackupType.FILE,
                path, "f", 100L, "abc", Instant.now(), null, null);
    }
}
