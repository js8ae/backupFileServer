package com.intocns.backup.domain.port;

import com.intocns.backup.domain.model.BackupType;
import com.intocns.backup.domain.model.HospitalId;

import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDate;

public interface BackupStoragePort {
    Path promoteToArtifacts(Path incomingDataPath, HospitalId hospitalId, BackupType type, String filename) throws IOException;
    /** 트랜잭션 안에서 호출되면 커밋 후에 이동(롤백 시 이동 안 함). 커밋 후 실패는 예외 대신 로그로 남는다 */
    void moveToTrash(Path artifactPath) throws IOException;
    void restoreFromTrash(Path artifactPath) throws IOException;
    String sha256(Path path) throws IOException;
    long size(Path path) throws IOException;
    /** trash 이동 시각(파일 mtime)이 cutoff 날짜 이하(UTC)인 파일을 영구 삭제. 삭제된 파일 수 반환 */
    int purgeTrash(LocalDate cutoff) throws IOException;
}
