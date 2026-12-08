# VARKA-640: The default `BIGINT` to `FLOAT` form at each width, on every AVX2 host

## 1. Where this came from

Row 600's part 600a (#1625, head `ed6d4ace513`) added two forms of the AVX2 `L2F` cast behind the
option `narrowConversionForm`: `WINDOWED` and `SCALAR`, beside today's default `ROUND_TO_ODD`. Its
first runner runs, one a width on the EPYC 7763, are in `results/VARKA-640-wide-conversion-runs.txt`
(run 45071805478 at 256 bits, run 45071808355 at `-XX:MaxVectorSize=16`). Rates in M/s:

| rung | width | round to odd | windowed | scalar lanes | scalar loop |
| :--- | ---: | ---: | ---: | ---: | ---: |
| L2 | 256 | 1608.0 | 2995.2 | 1123.2 | 2277.8 |
| L2 | 128 | 846.5 | 1862.7 | 1663.7 | 2277.8 |
| past L3 | 256 | 1341.4 | 1652.1 | 1027.7 | 1573.4 |
| past L3 | 128 | 811.2 | 1665.1 | 1521.1 | 1864.2 |
| L2, every value past 2^51 | 256 | 1606.4 | 1214.1 | 1122.4 | 2280.6 |
| L2, every value past 2^51 | 128 | 845.6 | 682.8 | 1663.7 | 2268.0 |

These are single runs, one a width, and the house rule asks for a ratio under about 1.3 times
to be re-run and compared by minimums before it is relied on; so the readings below are
directions until section 4's runs. `WINDOWED` beats today's default by about 1.9 times at 256
bits and 2.2 times at 128 in L2. Past L3 it reads ahead at both widths, by 1.23 times at 256
bits, a margin the re-run has to confirm. When every value is past `2^51`, where each group
takes the slow branch, it reads behind today's default: 0.76 of it at 256 bits and 0.81 at 128,
outside the 10% of `VARKA-600.md` 6.1 prediction 4. Today's default is slower than the scalar
loop in cache at both widths. At 128 bits no vector form reaches the scalar loop in L2, and
there `SCALAR` beats both vector forms when every value is past `2^51`; at 256 bits it is the
slowest form on that rung.

The owner approved this row on 23 November 2026 ("add a row"). His rule that a default may
differ by width, read from the emitted lane count, applies (row 600's plan, `VARKA-600.md` 3.1).

## 2. The admission check, done

The two runs stand as the only readings of the three forms at both widths. Each width has one
run, where `VARKA-600.md` 6 asks for two compared by minimums, and both are on one CPU model.
So nothing here is decided yet. The check rejects a default chosen from these two runs alone.
The re-runs of 23 November 2026 are listed in section 5.

## 3. What this row decides, beside row 600

Row 600's step 4 (`VARKA-600.md` 8) sets the 7763's default per width by its own rule: the
fastest form in L2 and L3 among those at least as fast as the scalar loop, else `SCALAR`. This
row owns what that rule does not weigh:

1. **The data.** The rule reads only rungs inside the window. A `WINDOWED` default is slower than
   today's on a column whose values are all past `2^51`. Decide whether that is acceptable, or
   whether the form needs a cheaper slow branch (at 128 bits, the `SCALAR` lanes in place of
   round to odd; at 256 bits `SCALAR` is slower than round to odd there),
   and measure a mixed rung, which `VARKA-600.md` 7 item 3 leaves unplanned.
2. **The 128-bit case.** No vector form reaches the scalar loop there, and `SCALAR` reads 73% of
   it, outside the 15% of `VARKA-600.md` 6.1 prediction 3. Decide between `SCALAR`, `WINDOWED`
   with a scalar slow branch, and a decline to the row path, which row 600's done-when allows
   only where a baseline shows the fused cast slower than Spark's.
3. **The hosts.** The forms run where `useAVX=2` resolves. Repeat both widths on the 7763 and
   run them on the EPYC 9V74 (`sql/varka/HARDWARE.md`), the other AVX2 runner, so that the
   default does not rest on one CPU model. The laptop under `-XX:UseAVX=2` is a Zen 5 forced to
   AVX2, so its runs serve diagnosis only and choose nothing.

## 4. Done when

The default form at each width is chosen from at least two runs a width on the 7763 and one on
the 9V74, past-window and mixed rungs included. The owner accepted non-7763 AVX2 hosts for
these readings on 8 December 2026, so section 5 also names the CPU of every run it records. The
result is recorded in section 5 with the runs' ids. A default that loses on a rung says by how
much and why that is accepted, and the losing forms stay as options. Row 600's 600b ships the
first per-width default by its own rule; this row does not hold it back, and confirms or
revises that default afterwards.

## 5. Outcome

Not decided. The runs of 23 November 2026 and 8 December 2026 are recorded; the mixed rung is
not, and at 128 bits the choice of form is still open.

On 23 November 2026 `VarkaWideConversionBenchmark` ran six times at master `241125b2f37`
(`benchmark.yml`, `create-commit=false`). Each run's provenance and results are copied into
`results/VARKA-640-wide-conversion-runs.txt` byte for byte, and each CPU below is the one its
provenance names:

| CPU | width | runs |
| :--- | :--- | :--- |
| AMD EPYC 7763 | 256 bits | 45125914714, 45125932383 |
| AMD EPYC 7763 | 128 bits (`-XX:MaxVectorSize=16`) | 45125949427, 45125966020 |
| AMD EPYC 9V74 | 256 bits | 45125982176 |
| AMD EPYC 9V74 | 128 bits (`-XX:MaxVectorSize=16`) | 45125998303 |

That is the run count section 4 asks for, with the past-window rung. The ladder on master has no
mixed rung, so section 4 is not met and no default is chosen here; the mixed rung needs code
first.

### The runs of 8 December 2026, on every AVX2 host

Sixteen more runs of `VarkaWideConversionBenchmark` were dispatched on 8 December 2026, eight at
256 bits and eight at `-XX:MaxVectorSize=16`. They ran on the fork, `MaxGekk/spark`, on branch
`varka-362b2-column-sum` at `555fd0725b7`, whose tree is identical to master `d328da2c9b5` (a git
diff between the two is empty): the `vecbricks/varka` runner pool was held through the evening by
the CPU-retry watchers of other dispatches. Every run passed `-XX:UseAVX=2`, a no-op on the
AVX2-only hosts and the flag that makes the AVX2 forms run as written on the AVX-512 ones (the
class note in `VarkaWideConversionBenchmark`); `expected-cpu` was blank, so each job took the host
the pool gave it. Each run's provenance and results are in
`results/VARKA-640-wide-conversion-runs.txt`, and each CPU is the one its provenance names:

| CPU | width | runs |
| :--- | :--- | :--- |
| AMD EPYC 7763 64-Core Processor | 256 bits | 48160134602, 48160171047 |
| AMD EPYC 9V74 80-Core Processor | 256 bits | 48159923892, 48160099280, 48160110360 |
| AMD EPYC 9V74 80-Core Processor | 256 bits | 48160145313, 48160157464 |
| Intel(R) Xeon(R) 6975P-C | 256 bits | 48160121720 |
| AMD EPYC 7763 64-Core Processor | 128 bits (`-XX:MaxVectorSize=16`) | 48160195586, 48160218376 |
| AMD EPYC 7763 64-Core Processor | 128 bits (`-XX:MaxVectorSize=16`) | 48160230912, 48160244316 |
| AMD EPYC 9V74 80-Core Processor | 128 bits (`-XX:MaxVectorSize=16`) | 48160256888 |
| Intel(R) Xeon(R) 6975P-C | 128 bits (`-XX:MaxVectorSize=16`) | 48160272114 |
| Intel(R) Xeon(R) 6973P-C | 128 bits (`-XX:MaxVectorSize=16`) | 48160206440 |
| Intel(R) Xeon(R) Platinum 8370C CPU @ 2.80GHz | 128 bits (`-XX:MaxVectorSize=16`) | 48160183854 |

**256 bits.** `WINDOWED` is the fastest form in L2 and L3 on every host, and the only form at
least as fast as the scalar loop: in L2, by the minimums of the runs, 3000.7 against 1611.3 for
round to odd and 2268.3 for the loop on the 7763, 3603.3 against 1952.3 and 2568.0 on the 9V74,
and 3117.8 against 1745.0 and 1943.5 on the Xeon 6975P-C. Its margin over the loop, 1.32 on the
7763, sits inside the house rule's about-1.3 band, so it is read by minimums: the two 8 December
7763 runs and the three earlier ones on the same CPU (45071805478, 45125914714, 45125932383) all
put it between 1.31 and 1.33 in L2 and L3. Past the window it loses to round to odd by about a
quarter on every host: 1214.1 against 1611.2 on the 7763, 1468.6 against 1876.1 on the 9V74 and
1304.7 against 1746.7 on the Xeon 6975P-C. So the rule of `VARKA-600.md` 8 picks `WINDOWED` at
this width, and the past-window loss is section 3 item 1's question, not a new one.

**128 bits.** `WINDOWED` is the fastest form in L2 on every host, at 2.0 to 2.2 times round to
odd, but no vector form reaches the scalar loop: `WINDOWED` reads 0.82 of it on the 7763 (1866.9
against 2268.3), 0.86 on the 9V74, and 0.96 on the two Xeons that are closest (1864.1 against
1943.3 on the 6975P-C and 2011.8 against 2092.5 on the 6973P-C). `SCALAR` is slower in L2, 0.66
to 0.83 of the loop, but past the window it is the fastest form, 1.44 to 2.13 times round to odd
on the same hosts. So the rule of `VARKA-600.md` 8 falls back to `SCALAR` here, and the data say
that a `WINDOWED` kernel whose slow branch were the scalar lanes would beat it everywhere: it
would take the in-window windowed rate and the past-window scalar rate. That form is not built.

**What the readings decide.** At 256 bits the form is `WINDOWED`, on every host, with the
past-window loss recorded. At 128 bits the winner depends on the data: `WINDOWED` in the window,
`SCALAR` past it, and the form that would take both is unbuilt. The per-width winners differ,
which the owner's rule allows (`VARKA-600.md` 3.1). The default is nevertheless not chosen:
section 4 also asks for a mixed rung, the ladder on master has none, and at 128 bits the choice
among `SCALAR`, the windowed form with a scalar slow branch and a decline is still open. Owed are
the mixed rung, and at 128 the form or the decline baseline.

One reading moved between the two sets. The 8 December 9V74 runs agree with each other (five at
256 bits) but read all three `L2F` forms differently from the 23 November 9V74 run, `WINDOWED`
3603.3 against 4131.1 and round to odd 1952.3 against 2357.4, while the scalar loop held near
2585; `SCALAR` rose to 1561.0 from 1018.0. The ordering inside the window is the same on both
days, and the row reads the ratios within a run, so the decision above does not rest on the
absolute level. The 7763 runs agree with their 23 November twins to a few percent in L2 and L3,
with the past-L3 windowed rung 5 to 10% lower on 8 December.

Against `VARKA-600.md` 6.1's registered bounds: prediction 1 holds on every host, at 1.32 times
the loop on the 7763 at 256 bits. Prediction 2, within 10% of the scalar loop at 128 bits, holds
only on the two Xeons nearest it (0.96) and misses by 14 to 18% on the 7763, the 9V74 and the
8370C. Prediction 3, `SCALAR` within 15% of the loop, misses at both widths, 0.66 to 0.83 at 128
bits and 0.36 to 0.50 at 256. Prediction 4, `WINDOWED` past the window within 10% of round to
odd, misses on every host by 22 to 25%. Prediction 5 holds for `WINDOWED` past L3 at 256 bits
(1.02 to 1.17 of the loop) but not for `SCALAR` (0.37 to 0.60), and at 128 bits `WINDOWED` is 10
to 24% below the loop.
