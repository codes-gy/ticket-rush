#!/usr/bin/env bash
# 좌석 선점 전략별 k6 부하 테스트 실행기 (로컬 Docker). docs/load-test.md 참고.
# 사용법: load-test/run.sh <redis|db> <SEATS> [USERS] [DURATION]
# 전제: 앱 jar 빌드(./gradlew bootJar), 아래 이름의 Postgres/Redis 컨테이너가 같은 네트워크에 떠 있음.
set -euo pipefail
STRATEGY=${1:?strategy}; SEATS=${2:?seats}; USERS=${3:-200}; DURATION=${4:-30s}
NET=${NET:-tr-p2-net}; PG=${PG:-tr-p2-pg}; REDIS=${REDIS:-tr-p2-redis}; APP=${APP:-tr-p2-app}
APP_CPUS=${APP_CPUS:-4}
ROOT=$(cd "$(dirname "$0")/.." && pwd)
OUT="$ROOT/load-test/results"; mkdir -p "$OUT"
TAG="${STRATEGY}-seats${SEATS}-vus${USERS}"
JAR=$(ls "$ROOT"/build/libs/*-SNAPSHOT.jar | grep -v plain | head -1)

docker rm -f "$APP" >/dev/null 2>&1 || true
MSYS_NO_PATHCONV=1 docker run -d --name "$APP" --network "$NET" --cpus "$APP_CPUS" --memory 2g \
  -v "$JAR:/app.jar:ro" \
  -e SPRING_DATASOURCE_URL="jdbc:postgresql://$PG:5432/ticket_rush" -e SPRING_DATA_REDIS_HOST="$REDIS" \
  -e SPRING_JPA_SHOW_SQL=false -e SEAT_HOLD_STRATEGY="$STRATEGY" \
  gradle:8.10-jdk21 java -jar /app.jar --queue.allow-batch-size=1000 --queue.allow-interval-ms=500 >/dev/null
CURL="curlimages/curl:8.11.1"
until MSYS_NO_PATHCONV=1 docker run --rm --network "$NET" "$CURL" -sf "http://$APP:8080/health" >/dev/null 2>&1; do
  [ "$(docker inspect -f '{{.State.Running}}' "$APP")" = "true" ] || { docker logs "$APP" | tail -30; exit 1; }
  sleep 2
done

ADMIN_EMAIL="admin-$(date +%s%N)@example.com"
MSYS_NO_PATHCONV=1 docker run --rm --network "$NET" "$CURL" -sf -X POST "http://$APP:8080/api/auth/signup" \
  -H 'Content-Type: application/json' -d "{\"email\":\"$ADMIN_EMAIL\",\"password\":\"admin-password-1\",\"name\":\"admin\"}" >/dev/null
docker exec "$PG" psql -U ticket_rush -qc "UPDATE users SET role='ADMIN' WHERE email='$ADMIN_EMAIL';" >/dev/null

stat_sql="SELECT xact_commit+xact_rollback, tup_updated, tup_returned+tup_fetched FROM pg_stat_database WHERE datname='ticket_rush';"
before=$(docker exec "$PG" psql -U ticket_rush -tAc "$stat_sql")
( while true; do docker stats --no-stream --format '{{.Name}},{{.CPUPerc}}' "$APP" "$PG" "$REDIS" 2>/dev/null; sleep 1; done ) > "$OUT/$TAG.cpu.csv" &
STATS_PID=$!

MSYS_NO_PATHCONV=1 docker run --rm --name "tr-p2-k6-$$" --network "$NET" -v "$ROOT/load-test:/scripts" \
  -e BASE_URL="http://$APP:8080" -e USERS="$USERS" -e SEATS="$SEATS" -e DURATION="$DURATION" \
  -e ADMIN_EMAIL="$ADMIN_EMAIL" -e RUN_ID="$TAG-$(date +%s)" \
  grafana/k6:1.0.0 run --quiet --summary-export "/scripts/results/$TAG.summary.json" /scripts/seat-hold.js \
  | tee "$OUT/$TAG.txt"

kill $STATS_PID 2>/dev/null || true
after=$(docker exec "$PG" psql -U ticket_rush -tAc "$stat_sql")
echo "pg_stat_database before=$before after=$after" | tee -a "$OUT/$TAG.txt"
docker rm -f "$APP" >/dev/null
