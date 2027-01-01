# VARKA-826: A shorter remainder by 7

## 1. Where this came from

Row 826 (`rows/826.md`), filed on the owner's word of 27 December 2026 from the solver search of
`m10/SCOPE.md`, item 161. `dayofweek`, `weekday`, `next_day`, `trunc` to a week and `weekofyear`
take a remainder by 7 with 12 lane operations. The search returned a last step of 2 operations
where the shipped one has 4, over a small range; the form below, with 7 in all for every int, was
then put together by hand (`m10/SPIKE_SOLVER_USES.md`, "The shorter form that came out").

This step adds the form as a fourth value of the option `floorMod7`. The default does not change.

**Still owed.** Taking a remainder by a multiplication and a shift is a known method: *Hacker's
Delight* has a section on it, "Remainder by Multiplication and Shifting Right". This step has not
been compared with the book, so the row still owes that comparison, and nothing here is claimed to
be new.

## 2. The admission check, done

- **The form is right for every int.** Both solvers prove it from the emitter's constants (3.2).
  The spike's Python evaluator also compared it with `Math.floorMod(v, 7)` on all `2^32` inputs.
  That run was not repeated here.
- **The last step's bound has room.** One fold and the sign fix give at most 163,841, which
  `v = -1` reaches. The step is right up to 178,956,972 and wrong at 178,956,973.
- **No other row has it.** The reciprocal weekday of `m4/VARKA-37.md`, section 2, whose multiplier
  is one less, holds over a bounded range of days, and so does Lemire's direct remainder
  (`m10/SCOPE.md`, item 82). Neither is built.

## 3. The design

### 3.1 The form

`FloorMod7.LOW_PRODUCT`, in `VarkaChronoLowering.emitFloorMod7`:

    y = (v & 0x7FFF) + (v >>> 15)
    y = y + 3 where v < 0
    r = (y * 0x24924925) >>> 29

The value is added at the end of the enum, so no other value's index moves.

### 3.2 Why it is exact

- `2^15` is 1 modulo 7, so the fold keeps the remainder of `v` read unsigned. For a negative `v`
  that reading is `v + 2^32`, and `2^32` is 4 modulo 7, so 3 more restores the remainder.
- `M = 0x24924925` is `2^32 / 7` rounded up, and `7 * M = 2^32 + 3`. Write `y = 7 * q + s`. Then
  `y * M` is `q * 2^32 + 3 * q + s * M`, and the multiply drops the multiple of `2^32`.
- What is left lies in `[s * 2^29, (s + 1) * 2^29)` for every `q` that occurs, so its top three
  bits are `s`.

`floor_mod7.smt2` states this as a lemma for each step and one for the whole. The last step needs
two lemmas, one for the wrap and one for the top bits. As one check, both solvers left it unknown.
Two `sat` checks show that `-1` reaches the bound and that a multiplier one less is wrong. A
multiplier one more is still right in this range, so no check claims otherwise.

### 3.3 Registered op counts

Lane operations of the remainder alone, and `IntVector` calls in `loopDense0`. The remainder and
the `weekday` row are counted from the emitter's code and held by a test. The other `MAGIC` counts
are the ones the suite already registers, and the `LOW_PRODUCT` ones are 5 less.

| | `MAGIC` (shipped) | `DIV` | `DIGIT_SUM` | `LOW_PRODUCT` |
|---|---|---|---|---|
| the remainder | 12 | 5 | 22 | 7 |
| of them multiplies | 2 | 1, and a divide | 0 | 1 |
| `weekday` | 17 | 10 | 27 | 12 |
| `dayofweek`, `dayofweek_iso`, `next_day` | 18 | | | 13 |
| `weekofyear` | 64 | | | 59 |
| `trunc` with a level column | 91 | | | 86 |

`DIV` has the fewest calls and is the slowest, since the int lane has no vector divide. So a count
does not choose the form.

### 3.4 What is deliberately unchanged

- The default, and with it `VarkaEmitBudget`'s weights, which count the shipped form.
- `vechrono`, whose own day of the week is compared in the pull request.
- The bounded forms of section 2.

### 3.5 The fuzzer's recorded seeds

`VarkaIrFuzzSuite` draws `floorMod7` from a stream whose order is frozen, so that a recorded seed
keeps its options. A fourth value would have redrawn the option in every seed. The frozen stream
still draws among the three first values, and the new one comes from a stream of its own, one draw
in four. Of the four seeds the suite pins, one now draws `LOW_PRODUCT` (iteration 195,413). It
checks a cap on the count of nodes, which the option does not move.

## 4. Files

| file | what |
|---|---|
| `VarkaEmitOptions.java`, `VarkaChronoLowering.java` | the value, its constants and its emission |
| `VarkaProofFiles.java`, `proofs/floor_mod7.smt2`, `proofs/README.md` | the proof |
| `VarkaEmitterChronoSuite.scala` | the tests of section 5 |
| `VarkaIrFuzzSuite.scala` | 3.5 |
| `VarkaEmitterParityBenchmark.java`, `dev/varka_bench_gate.py` | section 6's table, and its line in the gate of the results files |

## 5. Tests, and what each is for

- *the low-product floorMod variant is Math.floorMod on its edges and on random days*: the emitted
  kernel against the reference, at the int limits, the multiples of 7, the carry out of 15 bits and
  over the whole int range, with null lanes. The proof does not see a wrong instruction; this does.
- *each floorMod lowering costs what VARKA-826.md 3.3 registered*: the `weekday` row of 3.3.
- Four tests that run every value of the option now run this one: `weekofyear`, `dayofweek_iso`,
  `trunc` with a level column, and its opt-in sweep.
- `VarkaProofFilesSuite` holds the proof to the constants.
- The option matrix gets the configuration `floorMod7=LOW_PRODUCT` from the option's table.

## 6. The measurement

`VarkaEmitterParityBenchmark` already times `dayofweek` under the first three values. Its cases
stay as they are, and a new section times five functions under `MAGIC` and `LOW_PRODUCT`, side by
side, without nulls and with one row in seven null. It runs on an EPYC 7763 at 256 and at 128 bits
and on an EPYC 9V45, which has AVX-512. The control is the per-row `LocalDate` case of the
neighbouring section.

### 6.1 Predictions, registered before any run

1. `dayofweek`, `weekday`, `next_day` and `trunc` to a week: `LOW_PRODUCT` takes 10% to 30% less
   time a row on the 7763 at both widths.
2. On the 9V45 the same four gain less, 5% to 20%, since loads and stores are more of the time.
3. `weekofyear` gains under 8% everywhere: 5 operations of 64.
4. No function is slower by 3% or more at any width.

**The rule.** At a width where prediction 4 holds and the four functions of prediction 1 are faster
by 5% or more in two runs, `LOW_PRODUCT` becomes the default. If only some widths pass, the default
follows the width. Otherwise `MAGIC` stays and the reason is recorded.

## 7. Risks

1. A ratio this small can come from where the stack frame lands on an AVX2 machine
   (`sql/varka/.agents/measurements.md`). A default at 256 bits needs a sweep of stack depths.
2. The default's change moves more than the option: `VarkaEmitBudget`'s weights, the registered
   counts, `emitted_bytes.json` and the groups that wide projections split into.

## 8. Sequencing

1. The value, its proof, its tests and the benchmark's section (this step).
2. The three runs and their results files, and the predictions scored in section 9.
3. The default by the rule of 6.1, after the stack sweep, or the reason to keep `MAGIC`.
4. The comparison with *Hacker's Delight* (section 1).

## 9. Outcome

Step 1 is built (#2412, #2554). Step 2 is done: two runs at each width (31 December 2026 and 1
January 2027). **The rule asks for `LOW_PRODUCT` as the default at 128 bits on x86, keeps `MAGIC` at
512, and waits for the sweep at 256.** The first is built (9.1).

**The files.** The new sections are of commit `73cf9c64fb1`. Of the EPYC 7763 at 256 bits, run
52580126214 adds its section to `VarkaEmitterParityBenchmark-jdk25-runner-7763-results.txt`, and run
52580125572 is `-runner-epyc7763-2-results.txt`. The VARKA-313 table in both is one run's,
38802778502 of commit `f9410266231`, which the provenance files no longer name: the second is a copy
and not another repeat. Neither run kept the control of section 6, the `LocalDate` case. Run
52580125361 is the whole class on an EPYC 9V45 at 512 bits, `-runner-epyc9v45-results.txt`. Runs
52580125631 and 52580125445 were the ones at 128 bits: both drew another CPU than the 7763 and
stopped before the benchmark. Of commit `c45a8bb606c` are the two at 128 bits that ran on the 7763,
53055684292 (`-runner-epyc7763-128bit-results.txt`) and 53055675123
(`-runner-epyc7763-128bit-2-results.txt`), and the second on a 9V45, 53055695234
(`-runner-epyc9v45-2-results.txt`), whose other sections are a copy of the first's.

**The readings.** Time a row of `LOW_PRODUCT` against `MAGIC`, without nulls and with one row in
seven null:

| function | 7763, run 52580126214 | 7763, run 52580125572 | 9V45 |
|---|---|---|---|
| `dayofweek` | -27%, -42% | -40%, -42% | -31%, -30% |
| `weekday` | -26%, -30% | -41%, -28% | -15%, 0% |
| `next_day` | -28%, -31% | -45%, -34% | -13%, -14% |
| `trunc` to a week | -29%, -40% | -43%, -34% | -33%, -30% |
| `weekofyear` | -1%, -2% | -2%, -2% | -7%, -7% |

The runs of 1 January 2027, the same:

| function | 7763 at 128 bits, 53055684292 | 7763 at 128 bits, 53055675123 | 9V45, 53055695234 |
|---|---|---|---|
| `dayofweek` | -30%, -42% | -42%, -42% | -27%, -22% |
| `weekday` | -32%, -30% | -44%, -30% | -12%, -3% |
| `next_day` | -34%, -35% | -47%, -38% | -12%, -20% |
| `trunc` to a week | -33%, -21% | -45%, -36% | -26%, -19% |
| `weekofyear` | -2%, -2% | -2%, -2% | -7%, -7% |

**The predictions.**

1. Fell on the 7763, by gaining more: 26% to 45% at 256 bits, 11 readings of 16 past the 30%
   foreseen. At 128 bits the gain is 21% to 47%, 14 readings of 16 past the 30%.
2. Fell on the 9V45: `dayofweek` and `trunc` gain more than 20%, `weekday` with nulls nothing, and
   3% in the second run.
3. Holds: `weekofyear` gains 7% at most.
4. Holds at every width: no case is slower by 3%.

**The rule.**

- *At 256 bits* both runs meet its numbers. The default waits for the sweep of stack depths (risk
  1). Both forms move between the runs. Without nulls `MAGIC` differs by 23% to 31% on the four
  functions (`dayofweek`: 3533.5 and 2865.6 M rows/s) and `LOW_PRODUCT` by 2%; with nulls `MAGIC`
  differs by 7% at most and `LOW_PRODUCT` by 18% on `trunc` (5839.5 and 4937.1). The cause is not
  known: both runs are of one commit, JDK and CPU model, and the stack effect is fixed by those
  (`m8/VARKA-715.md` 2). Against the better `MAGIC` run `LOW_PRODUCT` still takes 26% to 29% less
  time without nulls.
- *At 512 bits* **`MAGIC` stays**, and that is final: `weekday` with nulls does not gain 5% in
  either run, 0% and 3%. The other three functions gain 11% or more in both.
- *At 128 bits* **the rule is met and asks for `LOW_PRODUCT`.** Prediction 4 holds and the least
  gain of the four functions is 21%. `MAGIC` without nulls moves between the runs by 22% to 27%
  (`dayofweek`: 1555.5 and 1897.0 M rows/s) and `LOW_PRODUCT` by 1%; against the better `MAGIC` run
  it still takes 30% to 34% less time there. The rule asks for no sweep at this width.

**Only x86 is measured.** Arm has 128 bits too, and no run there times `LOW_PRODUCT`. The step's
mask gave x86 and Arm opposite answers at this width (`VARKA-691.md` 9.3), so `MAGIC` stays on Arm
until two runs of the section there.

**Left:** a run on Arm; the sweep at 256, then the default there; and step 4. The repository has no
copy or notes of *Hacker's Delight*, so the comparison needs the book, and the form is not called
new until then. The command of the runs at 128 bits was:

```
run() { gh workflow run benchmark.yml -R vecbricks/varka --ref master -f create-commit=false \
  -f generate-tpcds=false -f class="*.VarkaEmitterParityBenchmark" "$@"; }
S="the week functions: two folds and a magic divide vs one fold and a low product (VARKA-826)"
run -f expected-cpu="AMD EPYC 7763" -f extra-java-options=-XX:MaxVectorSize=16 -f sections="$S"
```

### 9.1 The default at 128 bits on x86, built on 1 January 2027

**A session takes the form from its host.** `VarkaEmitOptions.hostFloorMod7` names `LOW_PRODUCT`
where the host is x86 and its vectors have 128 bits, and nothing elsewhere. `VarkaSessionEmit`
resolves it on the driver and the plan carries it to the executors, as it does for `zoneStepMask`.

- **The default of the option stays `MAGIC`.** A default that varied by host would make the
  committed hashes and bytes describe one machine (`VarkaHostIsa`, its class comment). So no hash,
  byte count, census or coverage row of the defaults moves, and of risk 2's list only the pinned arm
  below is left.
- **The width in bits decides, and not the lane count.** A kernel driven at the long lane, such as
  `dayofweek(ts)`, has half as many lanes. It takes the form too, and no run times it there.
- **AVX-512 CPUs held to 128 bits take it as well.** The rule speaks of the width, and the seven
  operations need nothing past SSE4.1 there. Both runs are of an AVX2 CPU.
- **A form that the options name wins**, so the matrix's `floorMod7=DIV` and `DIGIT_SUM` run on a
  128-bit host. `MAGIC` cannot be told from the default: a suite that wants it in a session there
  has no way to ask.
- **The pinned lanes of a suite do not move it**, nor does `chainCapLongBits`: both are not the
  host's width.
- **The weights of `VarkaEmitBudget` stay** those of `MAGIC`, 5 operations more a node. A group of
  week functions may so be split one output early at 128 bits, and never late.
- **The 128-bit census** in `docs/sql-varka.md` is of the defaults, so its week rows are `MAGIC`'s.
  The low product calls no kind of operation that `MAGIC` does not.

| test | the fault it is for |
| :--- | :--- |
| `VarkaEvaluatorComponentsSuite`, *a session on x86 at 128 bits takes the low product* | the form at 64, 256 or 512 bits, at an unread width or on Arm; a host's form laid over a named one; the width read from pinned lanes or from the chain cap; a record that loses the form when it is serialized |
| the same suite, the binding, the planted host and `VarkaHostOptions` | a record or a test helper that disagrees with the session |
| `VarkaTwoLaneHost128Suite`, `VarkaTwoLaneHost256Suite` | the answer of a real JVM under `-XX:MaxVectorSize=16` and `32`, held to constants |
| `VarkaEmittedBytesSuite`, the arm `floorMod7=LOW_PRODUCT` | a change of the bytes that such a session runs |

The faults to plant, each of which the first test must catch: drop `host.x86()`; write `<=` for `==`
in the width; pass the carried `longBits` in place of the host's in `VarkaSessionEmit.of(SQLConf)`;
and use `withFloorMod7` in `apply`. None was run: nothing here was compiled on the laptop.

**Owed by CI:** `emitted_bytes.json` for the new arm and its description, by
`dev/varka_regen_generated.sh --all`; the suites above; and the option matrix with `isa=w128`, the
platform where sessions change.
