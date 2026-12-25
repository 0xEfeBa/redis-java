# redis-java vs Redis

Machine: Apple M2, Darwin 25.6.0. Redis 8.12.2; redis-java on openjdk version "25.0.2" 2026-01-20.
Tool: redis-benchmark, 50 clients, 200000 requests per test, 100000 random keys, median of 5 rounds. Both servers on localhost, no persistence.

## Pipeline 1 (one request at a time per client)

| Test | Redis req/s | redis-java req/s | redis-java / Redis | p50 Redis ms | p50 redis-java ms |
|---|---:|---:|---:|---:|---:|
| PING_MBULK | 177,305 | 176,678 | 100% | 0.151 | 0.159 |
| SET | 182,482 | 177,620 | 97% | 0.143 | 0.159 |
| GET | 180,832 | 177,148 | 98% | 0.151 | 0.151 |
| INCR | 182,815 | 178,571 | 98% | 0.143 | 0.159 |
| LPUSH | 184,332 | 177,778 | 96% | 0.143 | 0.151 |
| RPUSH | 183,655 | 177,148 | 96% | 0.143 | 0.159 |
| LPOP | 180,668 | 177,620 | 98% | 0.151 | 0.151 |
| RPOP | 181,324 | 178,253 | 98% | 0.151 | 0.151 |
| SADD | 183,486 | 176,367 | 96% | 0.143 | 0.159 |
| HSET | 183,824 | 179,211 | 97% | 0.143 | 0.159 |
| SPOP | 180,343 | 178,253 | 99% | 0.151 | 0.151 |
| ZADD | 185,529 | 147,167 | 79% | 0.143 | 0.311 |
| LPUSH (needed to benchmark LRANGE) | 183,486 | 177,778 | 97% | 0.143 | 0.151 |
| LRANGE_100 (first 100 elements) | 79,777 | 75,103 | 94% | 0.327 | 0.535 |
| MSET (10 keys) | 127,714 | 119,832 | 94% | 0.327 | 0.383 |

## Pipeline 16

| Test | Redis req/s | redis-java req/s | redis-java / Redis | p50 Redis ms | p50 redis-java ms |
|---|---:|---:|---:|---:|---:|
| PING_MBULK | 1,369,863 | 1,408,451 | 103% | 0.319 | 0.351 |
| SET | 787,402 | 675,676 | 86% | 0.783 | 0.903 |
| GET | 1,360,544 | 1,324,503 | 97% | 0.359 | 0.447 |
| INCR | 947,867 | 692,042 | 73% | 0.655 | 0.975 |
| LPUSH | 956,938 | 1,117,318 | 117% | 0.655 | 0.551 |
| RPUSH | 1,030,928 | 1,025,641 | 99% | 0.583 | 0.567 |
| LPOP | 1,183,432 | 1,204,819 | 102% | 0.487 | 0.479 |
| RPOP | 1,162,791 | 1,169,591 | 101% | 0.463 | 0.471 |
| SADD | 803,213 | 598,802 | 75% | 0.751 | 0.959 |
| HSET | 751,880 | 664,452 | 88% | 0.783 | 0.975 |
| SPOP | 1,315,790 | 1,307,190 | 99% | 0.439 | 0.479 |
| ZADD | 564,972 | 212,089 | 38% | 1.191 | 3.335 |
| LPUSH (needed to benchmark LRANGE) | 888,889 | 1,086,956 | 122% | 0.663 | 0.575 |
| LRANGE_100 (first 100 elements) | 119,689 | 84,459 | 71% | 3.615 | 6.679 |
| MSET (10 keys) | 175,593 | 143,781 | 82% | 3.959 | 5.007 |
