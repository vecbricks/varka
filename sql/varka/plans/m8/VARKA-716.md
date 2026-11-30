# VARKA-716: Find why the math ports' kernels answer wrong bits on some runners

## 1. Where this came from

Two option matrix runs of 29 November 2026 failed the same test of `VarkaMathPortSuite`, "each
port's kernel answers StrictMath's and vfdlibm's bits on every sampled input", on a port's kernel
that answered other bits than `StrictMath`:

| run (MaxGekk/spark) | branch | bin and unit | what the kernel answered |
|---|---|---|---|
| 46286674032 | `varka-358f1-finish` at `38ba7ef7f` | b206, `useAVX=3` | `sinh`: 66 mismatches, `sinh(-1.5070394008089365)` read `-0.4262812850981404` against `StrictMath`'s `-2.1458919024913055` |
| 46292517441 | `varka-352b-spark-narrow` at `ed9bd44fe` | b178, `truncDate=RECOMPOSE` | `expm1`: 11 mismatches, `expm1(12.491731026757769)` read `3983.561348885083` against `266126.56134888506` |

Both bins ran on an AMD EPYC 9V74 (Zen 4, `MaxVectorSize=64`, `UseAVX=3`: eight double lanes),
by each bin's platform record. The suite's draws are seeded (`new SplittableRandom(0x345bL)`), so
the inputs were the same as in every run that passed. Neither configuration touches the math
family. Bin b178's rerun of 30 November passed. On master `3a8f778e817` the test passes on the
laptop (a Zen 5 core, AVX-512) under the defaults, `useAVX=2`, `useAVX=3` and
`truncDate=RECOMPOSE`, and in eight fresh JVMs under the AVX2 platform flags. The owner, on 30
November 2026, agreed to file it as a row of milestone 8 and to start a repeat on the runners.

It serves done-when item 5 of `m8/PLAN.md` 1.1: the math family is bit-exact to Spark by default,
and a port that answers other bits on some hosts is not, whatever its flag's default.

## 2. The admission check, done

1. **It is not the inputs.** The draws are fixed by seed, so the same rows passed and failed.
2. **It is not one branch's change.** The two branches share no math change beyond master: the
   first holds 358f1's `MathFinish` (no port uses it), the second only the fuzzer's narrow columns.
3. **It is a kernel's answer, not the oracle's.** The differences are large (`expm1` off by a
   factor of about 67), not an ULP, and the `StrictMath` value is the JDK's.
4. **What the check would have rejected.** A failure every run (a plain bug, found by any run), or
   one on a host the laptop matches. Neither: two failures in some hundreds of runs, both on the
   EPYC 9V74.

## 3. The design

### 3.1 Part 716a: the repeat on the runners (diagnosis, the lead's)

A throwaway workflow on the fork branch `varka-716-port-repeat-diag` (never to merge) runs the
one test in 24 runner jobs, each recording its CPU and vector width with
`.github/actions/record-runner-platform`, and in each job three fresh JVMs of each of the
defaults, `useAVX=3` and `truncDate=RECOMPOSE`. Its first run is MaxGekk/spark 46380605245, at
master `6cc1a91dd66`. It reads: how many runs fail, on which CPUs, under which configurations,
and on which ports and inputs. If the failures follow the EPYC 9V74 at eight lanes, the next run
adds `-XX:+PrintCompilation`, a JIT log of the failing kernel's class, and `-XX:UseAVX=2` beside
the default, to tell a C2 code-generation fault on that CPU from an emitter fault that only eight
lanes reach. What 716a finds goes in 9, and the fix is planned there as part 716b.

### 3.2 What is deliberately unchanged

No default is set from a port's measurement (357b6, 358f5) before 716a reads. The ports' flags
are off, so production runs the per-lane calls, which this failure has not touched.

## 4. Files

| file | what |
|---|---|
| `.github/workflows/varka-716-port-repeat.yml` | 716a, on the diagnostic branch only |
| `sql/varka/plans/m8/VARKA-716.md` | the reading, in 9; 716b's plan |

## 5. Tests, and what each is for

716a is the test: the suite's own differential, repeated where it failed.

## 6. The measurement

None: this row is about answers, not speed.

### 6.1 Predictions, registered before the run

1. The repeat fails only on EPYC 9V74 jobs, and on some of them.
2. Each failure is of an `exp`-family port (`exp`, `expm1`, `sinh`, `cosh`) at eight lanes, under
   any configuration, the defaults included.

## 7. Risks

1. **The repeat finds nothing** in 24 jobs: the failure is rarer, or the pool draws few EPYC
   9V74. Then 716a reruns with more jobs before any conclusion.
2. **A C2 fault on one CPU** is not Varka's to fix, but its default is: 716b would then keep the
   ports off on that host or shape, and report the fault upstream with a reproducer.

## 8. Sequencing

| part | where | what | waits on | builder |
|---|---|---|---|---|
| 716a | fork branch `varka-716-port-repeat-diag` | the repeat and its reading | nothing | the lead |
| 716b | planned in 9 from 716a's reading | the fix | 716a | to be decided |

357b6 and 358f5 wait on 716a's reading.

## 9. Outcome

Planned (30 November 2026); 716a's first run is dispatched.
