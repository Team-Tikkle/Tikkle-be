#!/usr/bin/env bash
# 한 커밋의 앱을 띄우고 부하 시나리오를 돌린다. 사용법은 README.md.
#
#   load-test/run.sh [-r 커밋] [-n 횟수] [시나리오 ...]
#
# 시나리오를 적지 않으면 전부 돌린다. 결과는 load-test/results/<커밋>/ 에 남는다.
set -euo pipefail
cd "$(dirname "$0")"
# Git Bash 가 컨테이너 안의 경로를 Windows 경로로 바꾸지 않게 한다
export MSYS_NO_PATHCONV=1

ALL="known unknown-1s unknown-3s unknown-10s poller-0 poller-20 poller-60 poller-unfilled lunch ladder ladder-limit"
REF=HEAD
RUNS=3
while getopts "r:n:h" option; do
  case $option in
    r) REF=$OPTARG ;;
    n) RUNS=$OPTARG ;;
    *) sed -n '2,6p' "$0"; exit 0 ;;
  esac
done
shift $((OPTIND - 1))
SCENARIOS=${*:-$ALL}
COMMIT=$(git rev-parse --short=7 "$REF^{commit}")
RESULTS=results/$COMMIT
mkdir -p "$RESULTS" .build

compose() { docker compose -f compose.yml "$@"; }
sql() { compose exec -T -e MYSQL_PWD=load-test-only mysql mysql -uroot -h127.0.0.1 --default-character-set=utf8mb4 -N tikkle_db; }

# 1. 비교할 커밋을 따로 풀어 빌드한다. 작업 중인 파일은 들어가지 않는다
if [ ! -f ".build/$COMMIT.jar" ]; then
  echo "== $COMMIT 빌드"
  rm -rf .build/src && mkdir -p .build/src
  git -C "$(git rev-parse --show-toplevel)" archive "$COMMIT" | tar -x -C .build/src
  # GRADLE_ARGS: JDK 21 의 위치를 알려 줘야 하는 PC 에서 쓴다
  (cd .build/src && sh ./gradlew bootJar -q --console=plain ${GRADLE_ARGS:-})
  cp .build/src/build/libs/*.jar ".build/$COMMIT.jar"
  rm -rf .build/src
fi
cp ".build/$COMMIT.jar" .build/app.jar

# 2. 빈 DB 에서 시작한다. 표는 앱이 뜨면서 만들고, 코인은 대역 서버에서 받아 온다
trap 'compose --profile k6 down -v -t 1 --remove-orphans >/dev/null 2>&1' EXIT
compose --profile k6 down -v -t 1 --remove-orphans >/dev/null 2>&1
echo "== 앱 시작"
if ! compose up -d --wait --quiet-pull > .build/up.log 2>&1; then
  tail -5 .build/up.log
  compose logs --no-color --tail 40 app mysql
  exit 1
fi
compose exec -T stub node /load-test/seed/seed.js | sql

app_log() { compose logs --no-log-prefix --no-color app; }
# 시세 한도 시나리오에서는 시세 조회 실패와 기본 코인 대체 로그가 나는 것이 정상이다
unexpected_errors() {
  local allowed='^$'
  [ "$1" = ladder-limit ] && allowed='UpbitTickerClient|TargetCoinRecommendationService'
  grep -E '^[0-9][0-9T:.+-]+ +ERROR ' | grep -vE "$allowed" || true
}

run_once() { # 시나리오 순번
  local scenario=$1 file="$RESULTS/$1-$2" run_id lines ledger etc invested
  rm -f "$file".*
  # 지난 실행이 만든 결제와 사전을 지워 매번 같은 상태에서 시작한다
  echo "DELETE FROM payment_events WHERE transaction_id LIKE 'lt-%'; DELETE FROM payment_category_mapping WHERE keyword LIKE '신규가맹점%';" | sql
  sleep 3
  run_id=$(date +%s)
  lines=$(app_log | wc -l)
  compose run --rm -T k6 run --quiet --no-usage-report -e SCENARIO="$scenario" -e RUN_ID="$run_id" -e RESULT_FILE="/load-test/$file.k6.json" /load-test/k6/load.js 2>&1 \
    | grep -E 'level=(error|warning)|ERRO|WARN' | sort | uniq -c | head -5 || true

  app_log | tail -n +$((lines + 1)) > "$file.app.log"
  unexpected_errors "$scenario" < "$file.app.log" > "$file.errors.txt"
  read -r ledger etc invested < <(echo "SELECT COUNT(*), COALESCE(SUM(category = 'ETC'), 0), COALESCE(SUM(status = 'INVESTED'), 0) FROM payment_events WHERE transaction_id LIKE 'lt-$run_id-%';" | sql | tr -d '\r')
  compose exec -T -e COMMIT="$COMMIT" -e LEDGER_ROWS="$ledger" -e ETC_ROWS="$etc" -e INVESTED_ROWS="$invested" \
    -e AI_TIMEOUTS="$(grep -c 'AI 분류 타임아웃' "$file.app.log" || true)" -e UNEXPECTED_ERRORS="$(wc -l < "$file.errors.txt" | tr -d ' ')" \
    stub node /load-test/report/report.js check "/load-test/$file.k6.json" "/load-test/$file.json" || return 1
  # 통과하면 정리한 결과만 남긴다. 어긋나면 원인을 볼 수 있게 로그를 남긴다
  rm -f "$file.k6.json" "$file.app.log" "$file.errors.txt"
}

echo "== 예열"
run_once warmup 0
FAILED=0
for scenario in $SCENARIOS; do
  for n in $(seq 1 "$RUNS"); do
    echo "== $scenario ($n/$RUNS)"
    run_once "$scenario" "$n" || FAILED=$((FAILED + 1))
  done
done

compose exec -T stub node /load-test/report/report.js summary "/load-test/$RESULTS" | tee "$RESULTS/summary.md"
[ "$FAILED" -eq 0 ] || { echo "검산에 실패한 실행 ${FAILED}번. $RESULTS 의 로그를 본다"; exit 1; }
