#!/usr/bin/env bash
# 2026-12-02 장애 후속(E): DB엔 active인데 파일이 없는 artifact 정리. 일회성, 재실행 안전.
#   RESTORE: trash 또는 trash-hold-*에 같은 크기 파일이 있음 → 원래 경로에 하드링크로 복구 (원본은 그대로 둠)
#   LOST:    어디에도 없음 → purged_at 마킹 + 쿼터 차감 (lost.sql)
#   CHECK:   자동 처리 안 함 — 비ASCII 경로(인코딩 불일치로 실물이 다른 이름일 수 있음) / root 밖 경로 / 크기 불일치
#
# 사용: sudo bash recover-missing-artifacts.sh           # dry-run: 보고서와 lost.sql만 만든다
#       sudo bash recover-missing-artifacts.sh --apply   # 복구 + lost.sql 실행
set -euo pipefail

ENV_FILE=${ENV_FILE:-/etc/backup-server/backup-server.env}
APPLY=false; [[ ${1:-} == --apply ]] && APPLY=true

env_get() { sed -n "s/^$1=//p" "$ENV_FILE" | tail -1; }
DB_URL=$(env_get DB_URL); DB_USER=$(env_get DB_USER)
ART=$(env_get BACKUP_ARTIFACTS_ROOT); TRASH=$(env_get BACKUP_TRASH_ROOT)
MYSQL_PWD=$(env_get DB_PASSWORD); export MYSQL_PWD

# jdbc:mariadb://host[:port]/db[?params]
hp=${DB_URL#jdbc:mariadb://}; hp=${hp%%/*}
DB=${DB_URL#jdbc:mariadb://*/}; DB=${DB%%\?*}
HOST=${hp%%:*}; PORT=3306; [[ $hp == *:* ]] && PORT=${hp##*:}

CLI=$(command -v mariadb || command -v mysql) || { echo "mariadb/mysql 클라이언트가 없습니다" >&2; exit 1; }
sql() { "$CLI" -h "$HOST" -P "$PORT" -u "$DB_USER" -D "$DB" --default-character-set=utf8mb4 --batch --skip-column-names "$@"; }

OWNER=$(stat -c %U "$ART")
NOW=$(date '+%F %T')  # 앱(JVM 로컬시각)과 같은 기준으로 저장
OUT=./recover-missing-$(date +%Y%m%d-%H%M%S)
mkdir -p "$OUT"
: > "$OUT/restore.tsv"; : > "$OUT/lost.tsv"; : > "$OUT/check.tsv"

sql --quick -e "SELECT id, cocode, type, size_bytes, storage_path FROM backup_artifact WHERE purged_at IS NULL" > "$OUT/active.tsv"
mapfile -t holds < <(ls -1d "$TRASH"-hold-* 2>/dev/null | sort -r)

while IFS=$'\t' read -r id cocode type size path <&3; do
    [[ -e $path ]] && continue
    row="$id"$'\t'"$cocode"$'\t'"$type"$'\t'"$size"$'\t'"$path"
    rel=${path#"$ART"/}
    if [[ $rel == "$path" ]]; then
        echo "$row"$'\t'outside_root >> "$OUT/check.tsv"; continue
    fi

    cands=("$TRASH/$rel")
    for h in "${holds[@]}"; do cands+=("$h/$rel"); done
    src=""; reason=""
    for c in "${cands[@]}"; do
        [[ -f $c ]] || continue
        if [[ $(stat -c %s "$c") == "$size" ]]; then src=$c; break; fi
        reason="size_mismatch:$c"
    done

    if [[ -n $src ]]; then
        echo "$row"$'\t'"$src" >> "$OUT/restore.tsv"
        if $APPLY; then
            [[ $id =~ ^[0-9a-f-]{36}$ ]] || { echo "잘못된 id: $id" >&2; exit 1; }
            # 스냅샷 이후 앱이 정상 evict한 artifact면 복구하지 않음 (purged인데 artifacts에 고아 파일이 남는 것 방지)
            if [[ -z $(sql -e "SELECT 1 FROM backup_artifact WHERE id = '$id' AND purged_at IS NULL") ]]; then
                echo "skip(이미 purged): $path" >&2
            else
                sudo -u "$OWNER" mkdir -p "$(dirname "$path")"
                sudo -u "$OWNER" ln "$src" "$path" || echo "복구 실패: $path" >&2
            fi
        fi
    elif [[ -n $reason ]]; then
        echo "$row"$'\t'"$reason" >> "$OUT/check.tsv"
    elif LC_ALL=C grep -q '[^ -~]' <<< "$path"; then
        echo "$row"$'\t'non_ascii_path >> "$OUT/check.tsv"
    else
        echo "$row" >> "$OUT/lost.tsv"
    fi
done 3< "$OUT/active.tsv"

{
    echo "START TRANSACTION;"
    while IFS=$'\t' read -r id _; do
        [[ $id =~ ^[0-9a-f-]{36}$ ]] || { echo "잘못된 id: $id" >&2; exit 1; }
        # 쿼터 먼저(아직 active일 때만), 그다음 purged 마킹 — 재실행해도 이중 차감 없음
        echo "UPDATE hospital_quota q JOIN backup_artifact a ON a.cocode = q.cocode SET q.used_bytes = GREATEST(0, q.used_bytes - a.size_bytes), q.last_calculated_at = '$NOW' WHERE a.id = '$id' AND a.purged_at IS NULL;"
        echo "UPDATE backup_artifact SET purged_at = '$NOW' WHERE id = '$id' AND purged_at IS NULL;"
    done < "$OUT/lost.tsv"
    echo "COMMIT;"
} > "$OUT/lost.sql"

if $APPLY && [[ -s $OUT/lost.tsv ]]; then
    sql < "$OUT/lost.sql"
fi

echo "결과 디렉토리: $OUT"
echo "  active  $(wc -l < "$OUT/active.tsv")"
echo "  RESTORE $(wc -l < "$OUT/restore.tsv")  (restore.tsv)"
echo "  LOST    $(wc -l < "$OUT/lost.tsv")  (lost.tsv, lost.sql)"
echo "  CHECK   $(wc -l < "$OUT/check.tsv")  (check.tsv — 수동 확인)"
$APPLY || echo "dry-run입니다. 파일을 확인한 뒤 --apply로 다시 실행하세요."
