"""load-test/results/round*/ 의 k6 요약과 CPU·pg_stat 샘플을 표로 정리한다. 사용법: python load-test/summarize.py [측정 초=30]"""
import csv, glob, json, os, re, sys

window = float(sys.argv[1]) if len(sys.argv) > 1 else 30.0
root = os.path.join(os.path.dirname(os.path.abspath(__file__)), "results")
print("| 라운드 | 전략 | 좌석 수 | 선점 요청/s | 성공 | 409 | 실패율 | 선점 p95 (ms) | 선점 avg (ms) | 앱 CPU avg | PG CPU avg | Redis CPU avg | PG 트랜잭션 | PG 갱신 행 |")
print("| :--- | :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |")
for summary in sorted(glob.glob(os.path.join(root, "round*", "*.summary.json"))):
    rnd = os.path.basename(os.path.dirname(summary))
    tag = os.path.basename(summary).replace(".summary.json", "")
    strategy, seats = re.match(r"(\w+)-seats(\d+)-", tag).groups()
    m = json.load(open(summary, encoding="utf-8"))["metrics"]
    succ = m["hold_success"]["count"]
    conf = m["hold_conflict"]["count"]
    unexpected = m["hold_unexpected"]
    total = unexpected["passes"] + unexpected["fails"]  # Rate: passes = true(=예상 밖 응답) 개수
    fail_rate = unexpected["value"] * 100
    p95 = m["hold_duration"]["p(95)"]
    avg = m["hold_duration"]["avg"]
    # docker stats 샘플은 (앱, PG, Redis) 순서의 묶음이다. 측정 구간만 보려고 앱 CPU가 100% 이상인 묶음만 평균한다.
    rows = [r for r in csv.reader(open(summary.replace(".summary.json", ".cpu.csv"), encoding="utf-8")) if len(r) == 2 and r[1].endswith("%")]
    busy = {"tr-p2-app": [], "tr-p2-pg": [], "tr-p2-redis": []}
    for i in range(0, len(rows) - 2, 3):
        group = {name: float(v[:-1]) for name, v in rows[i:i + 3]}
        if group.get("tr-p2-app", 0) >= 100 and len(group) == 3:
            for k in busy:
                busy[k].append(group[k])
    def avg_of(name, busy_only=False):
        vals = busy[name]
        return sum(vals) / len(vals) if vals else 0.0
    txt = open(summary.replace(".summary.json", ".txt"), encoding="utf-8").read()
    b, a = re.search(r"before=([\d|]+) after=([\d|]+)", txt).groups()
    b = [int(x) for x in b.split("|")]; a = [int(x) for x in a.split("|")]
    print(f"| {rnd} | {strategy} | {seats} | {total / window:,.0f} | {succ:,} | {conf:,} | {fail_rate:.2f}% | {p95:.1f} | {avg:.1f} | "
          f"{avg_of('tr-p2-app', True):.0f}% | {avg_of('tr-p2-pg'):.0f}% | {avg_of('tr-p2-redis'):.0f}% | {a[0]-b[0]:,} | {a[1]-b[1]:,} |")
