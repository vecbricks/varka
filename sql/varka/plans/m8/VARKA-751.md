# VARKA-751: hypot's fdlibm 5.3 port as Varka IR

## 1. Where this came from

Row 751 of `m8/PLAN.md` (back from `m10/SCOPE.md` item 140 by the owner's word of 10 December
2026: measurement is the only gate). `hypot` is the one math function that fuses nowhere:
`VARKA-358.md` 11 records that after 358a2 it stays the row path's, because `MathFn` has no
`HYPOT` and the port was never written. This task writes the port from fdlibm 5.3's `e_hypot.c`
over the lane `SQRT`, with `vfdlibm`'s `Hypot.java` as reference and oracle, behind its own emit
flag `mathPortHypot`, as `mathPortPow` (358f3, #2040) and the atan2 flag are.

The lead's decision for this build (option a): the flag defaults OFF and `hypot` declines at the
defaults, as today; this is what every port flag does until its measurement sets the default.
The coverage row and the default flip come together, after the EPYC 7763 run, because the
coverage suite compiles every row at the defaults and a row for a function that declines there
would be a false claim.

## 2. The admission check, done

Three things had to hold before the emitter work. Each was checked on 13 December 2026 on the
JDK 25 laptop (256-bit datapath), by the tests of section 5 that carry it.

1. **The tree answers `StrictMath.hypot`'s bits.** The port's IR, evaluated by the reference
   evaluator (`VarkaReference.mixedValue`, no emitter involved), equals `StrictMath.hypot` on
   the fixed pairs: every special pair, the C's thresholds and their neighbours (`2^60` ratio,
   `2^500`, `2^-500`, the subnormal bound `0x000fffff`), the 20 CORE-MATH hard cases of
   `hypot-coremath.txt` and the 20 equal-high-word pairs of `hypot-order.txt`, each in all eight
   sign and order variants. Test `hypotReferenceEvaluatesThePort`. It would have rejected the
   design had the blends not been able to hold ha and hb apart from the scaled values (the
   stale-words trap, `PROOFS.md` L16): the planted fault `HYPOT_REFRESHED_WORDS` fails it.
2. **The chain fits a port's cap and the compiler's budgets.** The root's depth is 31, above the
   projection cap `MAX_CHAIN_DEPTH` (16) and within `PORT_MAX_CHAIN_DEPTH` (64);
   `chainDepthCap` of the root at the defaults is 64 and `VarkaLoopEmitter.fitsBudgets` holds.
   Test `hypotDepthIsWithinThePortCap`. A port deeper than 64 would have needed the pow-sized
   cap (128) or a split.
3. **No per-lane call exists to fall back to.** Every place where `pow` and `atan2` keep the
   call on a host fact (flag off, JDK other than 25, 64-bit masks at two lanes, `cse=false`,
   budgets) is a decline for `hypot`. The compiler arm checks them in that order and names the
   reason; the decline test lists each.

## 3. The design

### 3.1 The port

`VarkaMathPort.hypot(x, y)` is `e_hypot.c` line by line over the long-lane view, every branch
computed in every lane and blended last return first:

- order the operands by their sign-cleared bits compared as longs (`PROOFS.md` L21), not by the
  C's high words, so equal high words give the larger magnitude first, as `StrictMath.hypot`
  does;
- the words `ha`, `hb` are held apart from the values and refreshed never (L16): the `2^1022`
  scaling multiplies `a` and `b` but leaves the words as they were;
- `k` selects the `2^(k)` rescale after the root; the subnormal and tiny arms scale by `2^1022`;
- the root is `SQRT` of the `r1`/`r2` blend chosen by `b < a - b`;
- infinities and NaNs are answered in the vector (L22): an infinity wins over a NaN, two NaNs
  take the sum (their payload is the open lane `VarkaSameAnswer` compares as "both NaN");
- the result is gated by `known(x) and known(y)`, else `x + y`, so a null operand makes a null
  lane whatever the other is (`hypot(NULL, Inf)` must be NULL).

### 3.2 The compiler arm and the flag

`VarkaMathCompiler` gets `case Hypot` with owner row 751. It has no per-lane arm: it declines,
naming why, when `mathPortHypot` is off, the JDK is not 25 (`hypotAnswersSparksCall`, where
`Math.hypot` is `StrictMath.hypot`), the masks would box at two 64-bit lanes, `cse` is off, or
the port does not fit the budgets. `mathPortHypot` is a `VarkaEmitOption.Flag` (`Reason.MACHINE`,
tag `portHypot`, `Subject.DEFAULTS`, read by `MathBinary`, the matrix anchor: `hypot` builds no
`MathBinary` itself), with its record component, builder, `withMathPortHypot` and
`option-classes.tsv` row, and `mathPortHypot` in `VarkaMatrixRuns.C2_OPTIONS` so the matrix
reruns the suites with it on.

### 3.3 What is deliberately unchanged

- No `MathFn.HYPOT` and no IR node: the port is built of existing nodes, so no node walker and
  no registry rule is touched.
- No coverage row and no default flip (section 1); the row stays **Started**.
- The fdlibm ports of `pow` and `atan2` and their flags (345, 358f3, 750).

### 3.4 Registered op counts

Not applicable: the port is a new tree, not a change to an existing node's op count. Its depth
(31) is asserted by section 5's `hypotDepthIsWithinThePortCap`.

## 4. Files

| file | what |
|---|---|
| `codegen/varka/VarkaMathPort.java` | `hypot`, its constants, six planted faults, `hypotAnswersSparksCall` |
| `codegen/VarkaMathCompiler.java` | `case Hypot`, the owner row, the decline reasons |
| `codegen/varka/VarkaEmitOptions.java`, `VarkaEmitOption.java` | the `mathPortHypot` flag |
| `codegen/varka/VarkaFamily.java` | the math family's description |
| `sql/varka/matrix/option-classes.tsv` | the flag's row |
| `docs/sql-varka.md`, `sql/varka/coverage.json` | generated, plus one hand-kept sentence |
| tests | `VarkaMathPortSuite`, `VarkaMathCompilerSuite`, `VarkaMathExactSuite`, `VarkaEmitOptionSuite`, `VarkaMatrixSuite`, `VarkaMatrixRuns`, `VarkaCoverageSuite` (hypot is matched-only-to-decline), `VarkaFilterExecSuite` |
| `VarkaHyperbolicPortBenchmark.java` | hypot's arm |

## 5. Tests, and what each is for

All in `VarkaMathPortSuite` unless named, at three vector widths where a width matters.

- `hypotSampledDifferential`: five draws (ordinary, threshold, subnormal, special, equal high
  word) against `StrictMath.hypot`, `Math.hypot` and vfdlibm's `Hypot`, bit for bit, two NaNs
  compared as "both NaN". Catches a wrong constant or blend anywhere in the C.
- `hypotFixedVectorsAnswerTheOracles`: the fixed pairs and the hard cases, over null patterns and
  lengths. Catches a wrong order, a stale word and the null trap.
- `hypotNullAgainstEveryKindOfOperand`: a null in either operand over an infinity, a NaN, a
  zero and a subnormal. Catches the null gate.
- `hypotReferenceEvaluatesThePort`, `hypotDepthIsWithinThePortCap`, `hypotAnswersSparksCallIsTheGate`,
  `hypotConstantsMatchTheirWords`: section 2's checks, the JDK gate, and each literal against
  the C's word.
- `hypotPlantedFaultsAreCaught`: six faults (early return dropped, words refreshed, `t2` and `y2`
  dropped, high-word order, infinity not over NaN) each fail the fixed vectors.
- `VarkaMathCompilerSuite`: at defaults `hypot` declines naming `mathPortHypot`; with the flag it
  builds the port; the flag is its own; each host decline names its reason.
- `VarkaMathExactSuite`: a hypot cell in the exact-port table under `mathPortHypot=true`.
- Option and matrix suites: the flag's class, its tag and its matrix configuration.
- `VarkaFilterExecSuite`: its residual example was `hypot`, which a matrix run with the flag on
  fuses, so it is now a rounding at a negative scale (declines under any option).

No pinned fixture moves. The two generated files that moved are the math family's description
row in `docs/sql-varka.md` and `sql/varka/coverage.json`.

## 6. The measurement

`VarkaHyperbolicPortBenchmark`, a new section `hypot(x, y)` (the thirteenth function; arm 1 the
row path, arm 2 vfdlibm, arm 4 the port inline; there is no arm 3 and no arm 5). Four input
classes: ordinary, threshold, one special pair in 64, every pair special. Dispatched on the EPYC
7763 at both widths after merge, with the flag on in the arm's own kernel; the section reports
the port against the row path (arm 1), the control. The default is flipped by the rule in 6.1.

### 6.1 Predictions, registered before the run

1. On ordinary pairs the port is at least 3x the row path at 256 bits (the row path is a scalar
   `StrictMath.hypot` call per row; the port is a long vector chain at 4 lanes, a guess to be scored).
2. On the dense special class the port is no slower than on the ordinary class, since every
   branch is blended in every lane.
3. The default flips to ON at both widths if prediction 1 holds at both; if it holds at 512 bits
   only, the default is width-dependent (row 600 allows this).

## 7. Risks

1. A wrong bit on a rare lane: the differential's draws and the hard cases; the planted faults
   show the fixed vectors are sensitive.
2. A mismatch the matrix finds with the flag on: `mathPortHypot=true` was run over the four
   suites touching hypot, 75 ok, 0 failed, 0 unfused.
3. A merge conflict with the atan2 branch (#2105) in the option lists: textual only.

## 8. Sequencing

1. This plan. 2. The port, flag, compiler arm, tests and benchmark arm (one commit; flag off).
3. The measurement, the coverage row and the default flip: row 751's remaining work, by the
   lead after merge.

## 9. Outcome

Not yet: the measurement is the lead's to dispatch after merge. The port and its flag are built;
`hypot` still declines at the defaults.
