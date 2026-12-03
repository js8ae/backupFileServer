package com.intocns.backup.domain.port;

import com.intocns.backup.domain.model.BackupArtifact;
import com.intocns.backup.domain.model.BackupType;
import com.intocns.backup.domain.model.HospitalId;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ArtifactRepository {
    BackupArtifact save(BackupArtifact artifact);
    Optional<BackupArtifact> findById(UUID id);
    /** 비삭제 artifact를 id 순으로 afterId 다음부터 limit개 (keyset 페이지). afterId null이면 처음부터 */
    List<BackupArtifact> findActivePage(UUID afterId, int limit);
    List<BackupArtifact> findByHospitalId(HospitalId hospitalId);
    /** 해당 병원·타입의 비삭제 artifact를 오래된 순(ASC)으로 반환 */
    List<BackupArtifact> findByHospitalIdAndType(HospitalId hospitalId, BackupType type);
    List<BackupArtifact> findExpiredNotPurgedBefore(Instant threshold);
    /** 병원·타입별 최신 비삭제 artifact 생성 시각. 단일 GROUP BY 쿼리로 전체 조회. */
    List<LatestArtifactStat> findLatestStatPerHospitalAndType();
    /** @return true if actually marked (first time), false if already purged by another transaction */
    boolean markPurged(UUID id, Instant purgedAt);
    /** purged_at을 NULL로 복구. @return true if actually cleared */
    boolean clearPurged(UUID id);

    record LatestArtifactStat(HospitalId hospitalId, BackupType type, Instant latestCreatedAt) {}
}
