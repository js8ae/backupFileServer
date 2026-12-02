package com.intocns.backup.infrastructure.db;

import com.intocns.backup.domain.model.BackupArtifact;
import com.intocns.backup.domain.model.BackupType;
import com.intocns.backup.domain.model.HospitalId;
import com.intocns.backup.domain.port.ArtifactRepository;
import com.intocns.backup.domain.port.ArtifactRepository.LatestArtifactStat;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class JdbcArtifactRepository implements ArtifactRepository {

    private final JdbcClient jdbc;

    public JdbcArtifactRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public BackupArtifact save(BackupArtifact artifact) {
        jdbc.sql("""
                INSERT INTO backup_artifact
                    (id, cocode, type, storage_path, original_filename, size_bytes, sha256, created_at, expires_at, purged_at)
                VALUES
                    (:id, :cocode, :type, :storagePath, :originalFilename, :sizeBytes, :sha256, :createdAt, :expiresAt, :purgedAt)
                """)
                .param("id", artifact.id().toString())
                .param("cocode", artifact.hospitalId().cocode())
                .param("type", artifact.type().name())
                .param("storagePath", artifact.storagePath())
                .param("originalFilename", artifact.originalFilename())
                .param("sizeBytes", artifact.sizeBytes())
                .param("sha256", artifact.sha256())
                .param("createdAt", Timestamp.from(artifact.createdAt()))
                .param("expiresAt", artifact.expiresAt() != null ? Timestamp.from(artifact.expiresAt()) : null)
                .param("purgedAt", artifact.purgedAt() != null ? Timestamp.from(artifact.purgedAt()) : null)
                .update();
        return artifact;
    }

    @Override
    public Optional<BackupArtifact> findById(UUID id) {
        return jdbc.sql("SELECT * FROM backup_artifact WHERE id = :id")
                .param("id", id.toString())
                .query(this::mapRow)
                .optional();
    }

    @Override
    public List<BackupArtifact> findActivePage(UUID afterId, int limit) {
        return jdbc.sql("""
                SELECT * FROM backup_artifact
                WHERE purged_at IS NULL
                  AND id > :afterId
                ORDER BY id
                LIMIT :limit
                """)
                .param("afterId", afterId != null ? afterId.toString() : "")
                .param("limit", limit)
                .query(this::mapRow)
                .list();
    }

    @Override
    public List<BackupArtifact> findByHospitalId(HospitalId hospitalId) {
        return jdbc.sql("""
                SELECT * FROM backup_artifact
                WHERE cocode = :cocode
                ORDER BY created_at DESC
                """)
                .param("cocode", hospitalId.cocode())
                .query(this::mapRow)
                .list();
    }

    @Override
    public List<BackupArtifact> findByHospitalIdAndType(HospitalId hospitalId, BackupType type) {
        return jdbc.sql("""
                SELECT * FROM backup_artifact
                WHERE cocode = :cocode
                  AND type = :type
                  AND purged_at IS NULL
                ORDER BY created_at ASC
                """)
                .param("cocode", hospitalId.cocode())
                .param("type", type.name())
                .query(this::mapRow)
                .list();
    }

    @Override
    public List<BackupArtifact> findExpiredNotPurgedBefore(Instant threshold) {
        return jdbc.sql("""
                SELECT * FROM backup_artifact
                WHERE purged_at IS NULL
                  AND expires_at < :threshold
                """)
                .param("threshold", Timestamp.from(threshold))
                .query(this::mapRow)
                .list();
    }

    @Override
    public boolean markPurged(UUID id, Instant purgedAt) {
        int updated = jdbc.sql(
                "UPDATE backup_artifact SET purged_at = :purgedAt WHERE id = :id AND purged_at IS NULL")
                .param("purgedAt", Timestamp.from(purgedAt))
                .param("id", id.toString())
                .update();
        return updated > 0;
    }

    @Override
    public List<LatestArtifactStat> findLatestStatPerHospitalAndType() {
        return jdbc.sql("""
                SELECT cocode, type, MAX(created_at) AS latest_at
                FROM backup_artifact
                WHERE purged_at IS NULL
                GROUP BY cocode, type
                """)
                .query((rs, rowNum) -> new LatestArtifactStat(
                        new HospitalId(rs.getLong("cocode")),
                        BackupType.valueOf(rs.getString("type")),
                        rs.getTimestamp("latest_at").toInstant()
                ))
                .list();
    }

    @Override
    public boolean clearPurged(UUID id) {
        int updated = jdbc.sql(
                "UPDATE backup_artifact SET purged_at = NULL WHERE id = :id AND purged_at IS NOT NULL")
                .param("id", id.toString())
                .update();
        return updated > 0;
    }

    private BackupArtifact mapRow(ResultSet rs, int rowNum) throws SQLException {
        Timestamp expiresAt = rs.getTimestamp("expires_at");
        Timestamp purgedAt  = rs.getTimestamp("purged_at");
        return new BackupArtifact(
                UUID.fromString(rs.getString("id")),
                new HospitalId(rs.getLong("cocode")),
                BackupType.valueOf(rs.getString("type")),
                rs.getString("storage_path"),
                rs.getString("original_filename"),
                rs.getLong("size_bytes"),
                rs.getString("sha256"),
                rs.getTimestamp("created_at").toInstant(),
                expiresAt != null ? expiresAt.toInstant() : null,
                purgedAt  != null ? purgedAt.toInstant()  : null
        );
    }
}
