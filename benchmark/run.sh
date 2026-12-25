#!/usr/bin/env bash
# Compares redis-java with a real Redis on this machine using redis-benchmark.
#
#   ./benchmark/run.sh            # quick run
#   ROUNDS=3 N=500000 ./benchmark/run.sh
#
# Both servers run on localhost without persistence, with the same client
# tool and settings. Results go to benchmark/results.md.
set -euo pipefail
cd "$(dirname "$0")/.."

ROUNDS=${ROUNDS:-5}
N=${N:-200000}
CLIENTS=${CLIENTS:-50}
KEYSPACE=${KEYSPACE:-100000}
TESTS=${TESTS:-ping_mbulk,set,get,incr,lpush,rpush,lpop,rpop,sadd,hset,spop,zadd,lrange_100,mset}
REDIS_PORT=6391
JREDIS_PORT=6392
JAR=server/target/j-redis-server-1.0-SNAPSHOT.jar
OUT=benchmark/results.md
TMP=$(mktemp -d)

command -v redis-server >/dev/null || { echo "redis-server not found (brew install redis)"; exit 1; }
[ -f "$JAR" ] || ./mvnw -q -B package -pl server -DskipTests </dev/null

cleanup() {
  [ -n "${REDIS_PID:-}" ] && kill "$REDIS_PID" 2>/dev/null || true
  [ -n "${JREDIS_PID:-}" ] && kill "$JREDIS_PID" 2>/dev/null || true
  rm -rf "$TMP"
}
trap cleanup EXIT

redis-server --port $REDIS_PORT --save "" --appendonly no --daemonize no \
  --logfile "$TMP/redis.log" & REDIS_PID=$!
java -Xms1g -Xmx1g -jar "$JAR" --port $JREDIS_PORT --appendonly no --maxmemory 4gb \
  --maxmemory-policy noeviction >"$TMP/jredis.log" 2>&1 & JREDIS_PID=$!

for port in $REDIS_PORT $JREDIS_PORT; do
  for _ in $(seq 1 50); do redis-cli -p $port PING >/dev/null 2>&1 && break; sleep 0.2; done
done

# One run: prints "test,rps,p50" lines
bench() { # port pipeline requests
  redis-cli -p "$1" FLUSHALL >/dev/null
  redis-benchmark -p "$1" -c "$CLIENTS" -n "$3" -P "$2" -r "$KEYSPACE" -t "$TESTS" --csv -q 2>/dev/null \
    | tail -n +2 | tr -d '"' | awk -F, '{print $1","$2","$5}'
}

echo "Warming up (JIT)..."
bench $JREDIS_PORT 16 "$N" >/dev/null
bench $REDIS_PORT 16 "$N" >/dev/null

# Each test runs on both servers back to back, and the order flips every round,
# so background load and CPU frequency changes hit both sides alike.
ALL_TESTS=$TESTS
for P in 1 16; do
  for r in $(seq 1 "$ROUNDS"); do
    echo "pipeline $P, round $r"
    : >"$TMP/redis-P$P-$r.csv"; : >"$TMP/jredis-P$P-$r.csv"
    for t in ${ALL_TESTS//,/ }; do
      TESTS=$t
      if (( r % 2 )); then
        bench $REDIS_PORT "$P" "$N" >>"$TMP/redis-P$P-$r.csv"
        bench $JREDIS_PORT "$P" "$N" >>"$TMP/jredis-P$P-$r.csv"
      else
        bench $JREDIS_PORT "$P" "$N" >>"$TMP/jredis-P$P-$r.csv"
        bench $REDIS_PORT "$P" "$N" >>"$TMP/redis-P$P-$r.csv"
      fi
    done
  done
done
TESTS=$ALL_TESTS

python3 - "$TMP" "$ROUNDS" "$OUT" "$N" "$CLIENTS" "$KEYSPACE" <<'PY'
import sys, statistics, collections, platform, subprocess
tmp, rounds, out, n, clients, keyspace = sys.argv[1], int(sys.argv[2]), sys.argv[3], sys.argv[4], sys.argv[5], sys.argv[6]

def load(name, p):
    rps, p50 = collections.defaultdict(list), collections.defaultdict(list)
    order = []
    for r in range(1, rounds + 1):
        for line in open(f"{tmp}/{name}-P{p}-{r}.csv"):
            t, q, l = line.strip().split(",")
            if t not in order: order.append(t)
            rps[t].append(float(q)); p50[t].append(float(l))
    return order, {t: statistics.median(v) for t, v in rps.items()}, {t: statistics.median(v) for t, v in p50.items()}

cpu = subprocess.run(["sysctl", "-n", "machdep.cpu.brand_string"], capture_output=True, text=True).stdout.strip()
rv = subprocess.run(["redis-server", "--version"], capture_output=True, text=True).stdout.split()[2][2:]
jv = subprocess.run(["java", "-version"], capture_output=True, text=True).stderr.splitlines()[0]
lines = ["# redis-java vs Redis", "",
         f"Machine: {cpu}, {platform.system()} {platform.release()}. Redis {rv}; redis-java on {jv}.",
         f"Tool: redis-benchmark, {clients} clients, {n} requests per test, {keyspace} random keys, "
         f"median of {rounds} rounds. Both servers on localhost, no persistence.", ""]
for p in (1, 16):
    order, rr, rl = load("redis", p)
    _, jr, jl = load("jredis", p)
    lines += [f"## Pipeline {p}" + (" (one request at a time per client)" if p == 1 else ""), "",
              "| Test | Redis req/s | redis-java req/s | redis-java / Redis | p50 Redis ms | p50 redis-java ms |",
              "|---|---:|---:|---:|---:|---:|"]
    for t in order:
        ratio = jr.get(t, 0) / rr[t] if rr[t] else 0
        lines.append(f"| {t} | {rr[t]:,.0f} | {jr.get(t, 0):,.0f} | {ratio:.0%} | {rl[t]:.3f} | {jl.get(t, 0):.3f} |")
    lines.append("")
open(out, "w").write("\n".join(lines))
print("\n".join(lines))
PY
