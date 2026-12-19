# VARKA-751: hypot's fdlibm 5.3 port as Varka IR

## 1. Where this came from

Row 751 of `m8/PLAN.md` (back from `m10/SCOPE.md` item 140 by the owner's word of 10 December
2026: measurement is the only gate). `hypot` is the one math function that fuses nowhere:
`VARKA-358.md` 11 records that after 358a2 it stays the row path's. This task writes the port
from fdlibm 5.3's `e_hypot.c` over the lane `SQRT`, with `vfdlibm`'s `Hypot.java` as reference
and oracle, behind its own emit flag `mathPortHypot`, as `mathPortPow` (358f3) is.

The lead's decision (option a): the flag defaults OFF and `hypot` declines at the defaults, as
every port flag does until its measurement. The coverage row and the default flip come together
after the EPYC 7763 run, since the coverage suite compiles every row at the defaults and a row
for a function that declines there would be a false claim.

## 2. The admission check, done

Checked on 13 December 2026 on JDK 25, by the tests of section 5.

1. **The tree answers `StrictMath.hypot`'s bits.** The kernel built from the port's IR equals
   `StrictMath.hypot`, `Math.hypot` and `VFdlibm.hypot` on the fixed pairs (every threshold of the
   C with 16 neighbours each way, the zeros, infinities, NaNs and subnormals, the 20 CORE-MATH
   hard cases and the 20 equal-high-word pairs of `hypot-order.txt`, each in every sign and both
   orders) at 2, 4 and 8 lanes, and on five random draws. It would have been rejected had the
   blends not held ha and hb apart from the scaled values (`PROOFS.md` L16): the planted fault
   `HYPOT_REFRESHED_WORDS` fails it, as do the five other planted faults.
2. **The chain fits a port's cap.** The root's depth is 31, above `MAX_CHAIN_DEPTH` (16) and within
   `PORT_MAX_CHAIN_DEPTH` (64); `fitsBudgets` holds at the defaults.
3. **No per-lane call exists to fall back to**, so every host fact where `pow` keeps the call
   (flag off, JDK other than 25, 64-bit masks at two lanes, `cse=false`, budgets) is a decline.

## 3. The design

### 3.1 The port

`VarkaMathPort.hypot(x, y)` is `e_hypot.c` over the long-lane view, every branch computed in
every lane and blended last return first. The operands are ordered by sign-cleared bits compared
as longs (L21), not by the C's high words; `ha` and `hb` stay as they were when the `2^1022`
scaling multiplies `a` and `b` (L16); an infinity wins over a NaN and two NaNs take the sum
(L22; their payload is the open lane `VarkaSameAnswer` compares as "both NaN"); and the result
is gated by `known(x) and known(y)`, else `x + y`, so `hypot(NULL, Inf)` is NULL.

### 3.2 The compiler arm and the flag

`VarkaMathCompiler` gets `case Hypot` (owner row 751) with no per-lane arm: it declines, naming
why, when the flag is off, the JDK is not 25 (`hypotAnswersSparksCall`), the masks would box at
two 64-bit lanes, `cse` is off, or the port does not fit the budgets. `mathPortHypot` is a
`VarkaEmitOption.Flag` (`Reason.MACHINE`, tag `portHypot` (`noPortHypot` since the default flipped to true), read by `MathBinary`, the matrix
anchor), in `option-classes.tsv` and `VarkaMatrixRuns.C2_OPTIONS`.

### 3.3 What is deliberately unchanged

No `MathFn.HYPOT` and no IR node (so no node walker is touched); no coverage row (`hypot` is
listed matched-only-to-decline in `VarkaCoverageSuite`) and no default flip: the row stays
**Started** (until section 9's measurement). The benchmark's `hypot` arm is a separate part (section 8).

### 3.4 Registered op counts

Not applicable: a new tree, not a change to a node. Its depth is asserted in section 5.

## 4. Files

The port, its constants and six planted faults in `VarkaMathPort`; the arm in
`VarkaMathCompiler`; the flag in `VarkaEmitOptions`, `VarkaEmitOption`, `option-classes.tsv` and
`VarkaMatrixRuns`; the family text in `VarkaFamily`; generated `docs/sql-varka.md` and
`sql/varka/coverage.json`; the tests of section 5.

## 5. Tests, and what each is for

- `VarkaMathPortSuite`: `hypotSampledDifferential` (five draws against the three oracles),
  `hypotFixedVectorsAnswerTheOracles` (fixed pairs and hard cases, a null in either operand, lengths, three
  widths), `hypotDepthIsWithinThePortCap`,
  `hypotAnswersSparksCallIsTheGate`, and the six planted faults, each of which must fail.
- `VarkaMathCompilerSuite`: at the defaults `hypot` declines naming `mathPortHypot`; with it the
  port builds; each host decline names its reason.
- `VarkaMathExactSuite`: a `hypot` cell under `mathPortHypot=true`.
- Option and matrix suites: the flag's class, tag and configuration.
- `VarkaFilterExecSuite`: its residual example was `hypot`, which the flag-on matrix fuses, so it
  is a rounding at a negative scale now.

## 6. The measurement

`VarkaHyperbolicPortBenchmark` gets a `hypot(x, y)` section (arm 1 the row path, the control;
arm 2 vfdlibm; arm 4 the port; no arm 3), run on the EPYC 7763 at both widths after merge.

### 6.1 Predictions, registered before the run

1. At 256 bits the port is at least 3x the row path on ordinary pairs.
2. On the all-special class the port is no slower than on the ordinary class, every branch
   being blended in every lane.
3. The default flips to ON at both widths if 1 holds at both, else by width (row 600).

## 7. Risks

1. A wrong bit on a rare lane: the draws, the hard cases and the planted faults.
2. A mismatch with the flag on in the matrix: `mathPortHypot=true` was run over the four suites
   touching `hypot`: 75 ok, 0 failed, 0 unfused.

## 8. Sequencing

1. This plan. 2. The port, flag and arm (flag off). 3. The benchmark's `hypot` arm, its own part
   because the size cap holds. 4. The measurement, the coverage row and the default: the lead's.

## 9. Outcome

*16 December 2026.* The measurement ran, the rule of `VARKA-357.md` 12.6 (read with the row path
in the per-lane call's place, as the section "Row 751" there says) turns `mathPortHypot` on, and
the default is true. `hypot` now fuses at the defaults wherever the gate lets the port be built.

The EPYC 7763 at 256 bits, run 49670993546 (`refs/pull/2207/head`, commit `633294ee1d7`), in the
file `VarkaHyperbolicPortBenchmark-jdk25-runner-epyc7763-results.txt`, `Best Time(ms)` over
4,194,304 rows (ns a row in brackets):

| class | row path | vfdlibm | port | row path / port |
|---|---|---|---|---|
| `ordinary` | 107 (25.5) | 24 (5.8) | 19 (4.5) | 5.63 |
| `near the ratio 2^60` (no condition) | 143 (34.1) | 39 (9.3) | 31 (7.4) | 4.61 |
| `one pair in 64 special` | 113 (27.0) | 25 (5.9) | 19 (4.6) | 5.95 |
| `every pair special` | 119 (28.3) | 36 (8.7) | 31 (7.5) | 3.84 (port / row path 0.261) |

The rule: at least 1.3 on `ordinary` (5.63) and on `one pair in 64 special` (5.95), and the
port at most 1.3 times the row path on `every pair special` (0.261). All three hold, so the
default is on. A second 256-bit run on an EPYC 7763 (run 49758321148, 16 December 2026,
`...-runner-epyc7763-hypot-2-results.txt`) reads the same: 5.95, 6.30 and 0.254, so the rule
holds over the two runs its text reads. The bit-check notes read 0 differing rows on every class.

Predictions of 6.1: (1) holds, 5.63 against 3; (2) is wrong, the port is 1.63 times slower on
`every pair special` than on `ordinary` (31 ms against 19), though still 3.84 times faster than
the row path; (3) is scored at 256 bits only.

At 512 bits there is no reading: on the EPYC 9V45 the class dies in `exp` before `hypot`
(run 49746748480, the one of five dispatches on 16 December that drew a 9V45: run 49670998780
drew other CPUs in all six attempts, run 49736978074 two Xeons, and two more dispatches a 7763 and
a 9V74). The same failure at two lanes on x86 (the 128-bit width, not dispatched: the compiler
declines the port there anyway) was seen in a local run at `-XX:MaxVectorSize=16`. The failure is a finding,
not fixed here: see `VARKA-357.md` 12.6, "Finding, 16 December 2026". By 12.6 item 4 the
unmeasured widths take the code's default.

The section note in the results file still reads "off by default until this table decides it":
it records the flag as it stood at the run, and a results file is regenerated, not edited.

What moved: `mathPortHypot` defaults to true (`VarkaEmitOption`, `VarkaEmitOptions` and its
`DEFAULTS`, its tag `noPortHypot`); `hypot(x, x2)` is a row of `VarkaCoverageSuite`'s math table
and leaves `matchedOnlyToDecline` (now empty); the census entry is done; `emitted_bytes.json`,
`coverage.json`, `width_audit.json`, the refused list and `docs/sql-varka.md` were regenerated;
the option suites read the flag as on at the defaults. `hypot` at two 64-bit lanes still
declines, naming the boxing of its blends, in `VARKA-612-refused.txt`.
