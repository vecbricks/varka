# How the post "One engine, every number" was measured

The files, runs and commits behind the numbers of the milestone 8 post *One engine, every number*
([`POST_EVERY_NUMBER.md`](https://github.com/vecbricks/varka/blob/master/sql/varka/plans/m8/POST_EVERY_NUMBER.md), row 355).

## Method

The census is a committed file, regenerated from Spark's function registry and Varka's coverage
rows; a check fails the build when it is stale. The cast matrix, its proofs and the coverage rows
are committed beside it. The figure scripts read these files and stop when a total moves. Every
timing is a committed results file of a GitHub-hosted runner, JDK 25, one core.

## Figure by figure

- **Figure 1**, the filtered count: [`CountSurface-spark-4.3.0-jdk25-zen3-results.txt`](https://github.com/vecbricks/varka/blob/master/sql/varka/bench/benchmarks/CountSurface-spark-4.3.0-jdk25-zen3-results.txt) and
  [`CountSurface-varka-jdk25-zen3-results.txt`](https://github.com/vecbricks/varka/blob/master/sql/varka/bench/benchmarks/CountSurface-varka-jdk25-zen3-results.txt), one run (10 December 2026, an AMD EPYC 7763,
  1.5 GiB cached input, 78.5% of rows selected, equal checksums). The benchmark times the filtered
  count, not the division by n. The Varka arm is at 256 bits: the EPYC 7763 has no AVX-512, so 8.8
  is a 256-bit number. 22.5% of the Varka wall time is fixed cost outside the executor, so wall
  time is the headline and executor time the second figure. The older "0.8X to 10.2X" is against
  the fork's own Janino arm and is not used.
- **Figure 3**, the decimal lane pair, is a diagram of row 359's layout (the de-interleaved
  pair, [`VARKA-359.md`](https://github.com/vecbricks/varka/blob/master/sql/varka/plans/m8/VARKA-359.md)
  2.1) and reads no data. Its script is
  [`fig94.py`](https://github.com/vecbricks/varka/blob/master/sql/varka/plans/figures/fig94.py).
- **Figures 2, 4 and 5**, the census and the casts (Figure 4 drawn by
  [`fig93.py`](https://github.com/vecbricks/varka/blob/master/sql/varka/plans/figures/fig93.py),
  which checks its cells against the census's totals): [`census.tsv`](https://github.com/vecbricks/varka/blob/master/sql/varka/plans/m8/census.tsv),
  [`casts.tsv`](https://github.com/vecbricks/varka/blob/master/sql/varka/plans/m8/casts.tsv), [`coverage.json`](https://github.com/vecbricks/varka/blob/master/sql/varka/coverage.json) and the generated tables of
  [`sql-varka.md`](https://github.com/vecbricks/varka/blob/master/docs/sql-varka.md), on the post branch's merge of master `99f18a46bb4` (the census last
  changed at `55d83b22a2f`). `dev/varka_census.py --summary` reads 696 of 877 pairs and 106 legal
  casts there, and the same (131 of 180 entries, 80 casts fused at least in part) on master
  `6ba300c880a`, the merge of row 796's last part (#2295, 22 December 2026), the census freeze.
- **Figure 6**, the math functions: `MathSurface-{spark-4.3.0,varka}-jdk25-zen5-results.txt`
  ([`stock`](https://github.com/vecbricks/varka/blob/master/sql/varka/bench/benchmarks/MathSurface-spark-4.3.0-jdk25-zen5-results.txt),
  [`Varka`](https://github.com/vecbricks/varka/blob/master/sql/varka/bench/benchmarks/MathSurface-varka-jdk25-zen5-results.txt); EPYC 9V45, run [50774736485](https://github.com/vecbricks/varka/actions/runs/50774736485),
  master `463ea58b9bc`) and `MathSurface-{spark-4.3.0,varka}-jdk25-zen3-m8-results.txt`
  ([`stock`](https://github.com/vecbricks/varka/blob/master/sql/varka/bench/benchmarks/MathSurface-spark-4.3.0-jdk25-zen3-m8-results.txt),
  [`Varka`](https://github.com/vecbricks/varka/blob/master/sql/varka/bench/benchmarks/MathSurface-varka-jdk25-zen3-m8-results.txt); EPYC 7763, run [50766111216](https://github.com/vecbricks/varka/actions/runs/50766111216),
  master `08ba0b7d28f`), 21 December 2026, 100 million rows. The ratios are of the Best Time
  column, and the checksums of stock and Varka agree for every function. The datapath ratio of 512
  to 256 bits is 2.00 on the 9V45 and 1.00 on the 7763. Both runs exceed the benchmark's 5% bound
  on the share of wall time spent outside the executor on some Varka rows (up to 13.1% on the
  9V45), so the wall-time ratios understate Varka's executor gain there. The older files of 23
  November 2026, without the `-m8` suffix, are kept beside them.
- **The chains**: `DateChain-*` and `TimeChain-*` in [`sql/varka/bench/benchmarks/`](https://github.com/vecbricks/varka/blob/master/sql/varka/bench/benchmarks/), the four sets of
  [`VARKA-552.md`](https://github.com/vecbricks/varka/blob/master/sql/varka/plans/m8/VARKA-552.md) section 10 (runs [50307440110](https://github.com/vecbricks/varka/actions/runs/50307440110), [50307481303](https://github.com/vecbricks/varka/actions/runs/50307481303),
  [50307518212](https://github.com/vecbricks/varka/actions/runs/50307518212), [50307555108](https://github.com/vecbricks/varka/actions/runs/50307555108)); the medians are of twelve entries each, stock 4.3.0's rate
  against Varka's wall rate.
- **The port finding** (a port is not the default where it is slower):
  [`VarkaHyperbolicPortBenchmark-jdk25-runner-epyc7763-twelve-2-results.txt`](https://github.com/vecbricks/varka/blob/master/sql/catalyst/benchmarks/VarkaHyperbolicPortBenchmark-jdk25-runner-epyc7763-twelve-2-results.txt),
  run [49329214971](https://github.com/vecbricks/varka/actions/runs/49329214971), 14 December 2026.
- **Floating casts**:
  [`VarkaFloatingCastBaselineBenchmark-jdk25-runner-epyc7763-results.txt`](https://github.com/vecbricks/varka/blob/master/sql/core/benchmarks/VarkaFloatingCastBaselineBenchmark-jdk25-runner-epyc7763-results.txt),
  run [50456176407](https://github.com/vecbricks/varka/actions/runs/50456176407), 19 December 2026; Varka on against the same build's row path.
- **Floating arithmetic**:
  [`VarkaFloatingBaselineBenchmark-jdk25-runner-epyc7763-results.txt`](https://github.com/vecbricks/varka/blob/master/sql/core/benchmarks/VarkaFloatingBaselineBenchmark-jdk25-runner-epyc7763-results.txt) (run
  [50463610847](https://github.com/vecbricks/varka/actions/runs/50463610847), 256 bits) and
  [`its 128-bit file`](https://github.com/vecbricks/varka/blob/master/sql/core/benchmarks/VarkaFloatingBaselineBenchmark-jdk25-runner-epyc7763-128bit-results.txt)
  (run [50467253821](https://github.com/vecbricks/varka/actions/runs/50467253821)), the "DOUBLE arithmetic chain, no nulls" section; `signum` and `dt / x` at
  128 bits from
  [`VarkaFloatingArithmeticBaselineBenchmark-jdk25-runner-epyc7763-128bit-results.txt`](https://github.com/vecbricks/varka/blob/master/sql/core/benchmarks/VarkaFloatingArithmeticBaselineBenchmark-jdk25-runner-epyc7763-128bit-results.txt)
  (run [50582106559](https://github.com/vecbricks/varka/actions/runs/50582106559), after row 798's declines; the 0.2X of the earlier run [50494500943](https://github.com/vecbricks/varka/actions/runs/50494500943) is in
  its git history). Each ratio is Varka on against the same build's row path.
- **The nightly fuzz counts**: [`VARKA-355-nightly-fuzz-record.txt`](https://github.com/vecbricks/varka/blob/master/sql/varka/plans/m8/results/VARKA-355-nightly-fuzz-record.txt),
  read from the logs of the scheduled runs of [`varka-fuzz.yml`](https://github.com/vecbricks/varka/blob/master/.github/workflows/varka-fuzz.yml).

## Reading

The floating-point ground under the casts and the math: David Goldberg, "What Every Computer
Scientist Should Know About Floating-Point Arithmetic", in the numbered reprint of the Sun Studio
11 *Numerical Computation Guide*, Appendix D
(https://docs.oracle.com/cd/E19422-01/819-3693/ncg_goldberg.html): D.3.2 Relative Error and Ulps,
D.3.5 Exactly Rounded Operations, D.4.1.4 Operations, D.4.3 NaNs, D.5.2 Languages and Compilers
and D.7 Summary. Jean-Michel Muller and others, *Handbook of Floating-Point Arithmetic*, first
edition (2010, ISBN 978-0-8176-4704-9): 2.6.1 The ulp function and 4.2 Exact Operations.
