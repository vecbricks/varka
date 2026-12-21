# How the haversine post was measured

The runs, commits and settings behind the numbers of
[Faster Spark math with the same answers](https://vecbricks.github.io/faster-spark-math-same-answers/)
(`sql/varka/plans/m8/POST_HAVERSINE.md`, row 782). Its Table 1 is repeated here.

## Method

Each number is the `Per Row(ns)` column of a committed `VarkaHaversineBenchmark` results file
(`sql/catalyst/benchmarks/`), JDK 25 on GitHub-hosted runners: a 256-bit AVX2 server (AMD EPYC 7763), a 512-bit AVX-512 server (AMD
EPYC 9V45) at 512 and, with `-XX:MaxVectorSize=32`, 256 bits, and an Arm server (Neoverse N2,
128-bit). Each class ran 512 passes over 8,192 rows. Every kernel and every exact variant is
checked against Spark's bits before timing. Two 9V45 runners can differ by 20 percent. The baseline is Spark's
`UnsafeProjection` over the same Catalyst tree in the same build. The real code also tests each
column for null; the excerpt drops those tests.


## Table 1

| ns a row (times as fast as Spark) | Spark | first fix | + vector `atan2` | second fix | second fix + vector `atan2` | exact vector `sin`, `cos` |
|---|---|---|---|---|---|---|
| EPYC 7763 | 90.2 | 62.2 (1.45) | 61.2 (1.47) | 57.9 (1.56) | 51.3 (1.76) | not measured |
| EPYC 9V45, 256-bit | 57.2 | 39.9 (1.43) | 34.1 (1.68) | 30.6 (1.87) | 31.6 (1.81) | not measured |
| EPYC 9V45, 512-bit | 55.8 | 36.1 (1.55) | 29.7 (1.88) | 30.1 (1.85) | 29.3 (1.90) | 25.3 (2.21) |
| Neoverse N2 | 83.4 | 74.7 (1.12) | 69.4 (1.20) | 64.4 (1.30) | 57.1 (1.46) | not applicable |

*Table 1. Points anywhere on Earth; one run for each server, every column from it (the last
column is measured on the 9V45 at 512 bits only, whose row is its own run). In the same runs
the hand-written loops of the second fix read 48.5 ns on the 7763, 29.6 on the 9V45 at 256 bits and
28.5 at 512 bits, and the Vector API's inexact functions 23.9, 14.4 and 5.2, their rows off by up to
2 steps in the last binary place of the result at 256 bits and 6 at 512.*

## Which run backs which figure

| Figure or table | Runs | Commit |
|---|---|---|
| Before the first fix (Figure 6 and Figure 8 first-kernel bars, Figure 9 first bar) | 49104401035 (7763), 49104424465 (9V45, 512 bits), 49104443857 (9V45, 256 bits), 49104464754 (Neoverse N2) | `7497070cc52` |
| Table 1, Figures 6, 8 and 9 (Figure 9: 7763) | 49860826986 (7763), 49915482553 (9V45, 256 bits) | `8bf94850b76` (7763), `76865295e64` (9V45) |
| Table 1 and Figures 6 and 8, 9V45 at 512 bits; Figure 1 after the first fix, after the second fix and the exact vector `sin` and `cos` | 50626076480 | `b020da0266c` |
| Figure 1 first-kernel bar | 49104424465 | `7497070cc52` |
| Table 1 and Figures 6 and 8, Neoverse N2 row | 50004465741 | `a74b46b679d` |
| Not used | 49459922388, 49459926992, 49459931218, 49664821704, 49466540178, a Neoverse V3 run of the same class, committed as `arm-2` | |
| Java excerpt | `debugCodegen()` of the same expression on a separate vanilla Spark 5.0.0-SNAPSHOT build | `d95f1e070bc` |
| Laptop probe | `results/VARKA-789-chained-lane-calls.md` | |
