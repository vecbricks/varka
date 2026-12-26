# Spike: two more uses of the solver

26 December 2026. Two experiments, each meant to answer yes or no with numbers. Nothing here is
production code, and no kernel changes. All times are from the laptop, which was busy with other
work, under `nice -n 19`.

## Verdicts

- **A. A sum's unchecked chunk (milestone 10, item 168): yes.** The bound is proved for
  `DECIMAL` precisions 1 to 18, `INT` and `BIGINT`, under both solvers, in seconds.
- **The kernel design it decides:** if the lanes are added in 64 bits, the bound is on the rows
  of **all lanes together**, so a lane takes `floor(N / L)` rows. A lane takes `N` rows only if
  each lane is moved to the wide total on its own.
- **B. A search for shorter sequences (item 161): build the constant solving, not the blind
  search.** Enumeration was complete to 3 operations only and found nothing. A solver that fills
  the constants of short chains re-derived the leap test's unsigned compare, with signed
  compares on offer. It re-derived `floorMod(x, 7)` only when it was given the whole shape.
- **A shorter `floorMod(x, 7)` came out.** The solver found a 2-operation last step where the
  shipped form has 4. Composed by hand it gives 7 operations instead of 12, equal on all `2^32`
  inputs. It is not benchmarked.

## A. How many rows a decimal sum can add unchecked

### What was asked

For values `v` with `|v| <= 10^p - 1`, prove that a chunk of `n <= floor((2^63 - 1) / (10^p -
1))` rows never leaves the long at any partial sum, and that one row more can. Cover both signs,
1, 2, 4 and 8 lanes with the final add of the lanes, and NULL rows. Then `INT` and `BIGINT`.
Plant two faults and see each refused.

### What was run

`sql/varka/proofs/decimal_sum_chunk.smt2`, 344 checks, written by a script
(`~/varka-ops/spikes/sum-chunk/gen.py`), not rendered by `VarkaProofFiles`.

- **The induction.** The number of rows `k` is unknown and `B = 10^p - 1` is a literal, so each
  step is linear: after `k < N` rows with `|sum| <= k * B`, one more row does not wrap and
  leaves `|sum| <= (k + 1) * B`. A NULL row is `(ite valid v 0)`.
- **Sharpness.** A full chunk of the largest value, or of the smallest, and one more row wraps.
- **Lanes.** "Exact" means: the positive lane sums add to at most `2^63 - 1` and the negative
  ones to at least `-2^63`, so no order or tree of adds can wrap.

| Solver | Checks | Time | Result |
| :--- | ---: | ---: | :--- |
| Z3 5.1.0 | 344 | 2.52 s (1.50 s in an earlier run) | holds |
| cvc5 1.4.1 | 344 | 11.21 s (9.09 s earlier) | holds |

`dev/varka_prove.sh` needs no change: it runs every file that is not a prelude, and this one
is far under its limits, so it belongs on none of its lists.

Planted faults, each in a scratch copy that claims `unsat`. The committed file holds the same
two statements as `sat` witnesses.

| Planted claim (p = 18, N = 9) | Z3 | cvc5 | Exit |
| :--- | :--- | :--- | ---: |
| A chunk of 10 rows is safe | refused: `sat` | refused: `sat` | 1 |
| 2 lanes of 9 rows each add safely | refused: `sat` | refused: `sat` | 1 |

### The numbers

`N` is the largest chunk; the other columns are the rows one lane may take when the lanes are
added in 64 bits, `floor(N / L)`.

| Values | N | 2 lanes | 4 lanes | 8 lanes |
| :--- | ---: | ---: | ---: | ---: |
| p = 12 | 9,223,372 | 4,611,686 | 2,305,843 | 1,152,921 |
| p = 15 | 9,223 | 4,611 | 2,305 | 1,152 |
| p = 16 | 922 | 461 | 230 | 115 |
| p = 17 | 92 | 46 | 23 | 11 |
| p = 18 | 9 | 4 | 2 | 1 |
| `INT` | 4,294,967,296 (`2^32`) | `2^31` | `2^30` | `2^29` |
| `BIGINT` | 1 | - | - | - |

- **Per lane or all lanes.** Each lane holding `N` rows is safe in the lane and unsafe in the
  final add (`sat` at every `p` and `L`). `floor(N / L)` rows a lane is safe, and one more row
  a lane can wrap.
- **p = 18 has little room.** With 8 lanes, all-lanes means 8 rows a chunk: one row a lane.
  Moving each lane to the 128-bit total on its own allows 9 rows a lane, 72 a chunk. The second
  design is the better one from p = 17 up. Neither is measured.
- **`INT` is not symmetric.** The negative end binds: `2^32` rows of `Integer.MIN_VALUE` reach
  exactly `Long.MIN_VALUE`. Non-negative ints alone would allow `2^32 + 2`.
- **`BIGINT` has no chunk.** One row fits and two rows of `Long.MAX_VALUE` wrap, so a long sum
  needs a checked add or another method.

### Not shown

- No kernel reads the bound, and no test catches a chunk one row too long (item 168's
  done-when asks for both).
- The constants are not tied to code, so `VarkaProofFilesSuite` does not guard this file. It was
  not run: no JVM in this spike. By reading it, it compares only the files it renders.
- The count behind an average is not covered.
- Nothing is said about overflow of the 128-bit total.
- The proof speaks of the rows a chunk adds. It does not model the loop that splits a batch.

## B. A search for shorter instruction sequences

### What was asked

Item 161: list straight-line sequences over 32-bit lanes of the operations Varka emits, drop
those that fail on test values, prove the rest with Z3 and cvc5. Two targets, from the reference
formula only:

- `floorMod(x, 7)` for every int `x`;
- the leap-year test for every biased year from 0 to 102499.

Three sources of constants: (i) a small general pool, (ii) values derived from the divisor,
(iii) solved by the solver.

### What was run

Python in `~/varka-ops/spikes/lane-search/`, outside the repository. Two runs at a time, each a
Python process with at most one solver child, ten minutes a run. The author knew the known answers.
They were used to check the evaluator and the prover, and as the named sketches below, never in
forms (i) and (ii).

- **Evaluator.** All test lanes are packed into one Python integer, about 1.5 million candidates
  a second. It agrees with the solver's text on 1,200 random one-to-three-op programs.
- **Forms (i) and (ii).** Bottom-up, iterative deepening. A new value equal to an old one on 64
  test lanes is dropped. Operations: add, sub, and, or, xor, signed and unsigned min, max and
  compare, blend, masked add and sub, mask and/or/not, multiply by a constant, three shifts.
  The multiply of two lanes is left out.
- **A control** (`control.py`): with a fold `(x & 0x7FFF) + (x >>> 15)` as the target, the
  enumerator finds `and, lshr, add`. A review showed that a first version could not generate two
  independent operations on the same value. That was fixed, and the four runs below are the
  reruns. The control alone does not show the fix: the first version passed it too, through
  `x - (x >>> 15) * 0x7FFF`.
- **Pool (i):** 0, 1, 2, 3, 4, 8, 15, 16, 31, 32, 255, `0x7FFF`, `0xFFFF`, `0x7FFFFFFF`,
  `0x80000000`, -1, and the formula's own numbers (7, or 4, 100, 400). Shift counts 1, 2, 3, 4,
  8, 15, 16, 31.
- **Pool (ii):** by rule from each divisor: `d`, `d - 1`, the inverse of its odd part modulo
  `2^32` and the quotient bound, round-up reciprocals, fold masks where `2^k = 1 mod d`, and
  `2^32 mod d`. These rules are number theory that a person put in: that is the hint.

### The proofs of the known forms

| Form | Z3 | cvc5 |
| :--- | :--- | :--- |
| Leap hash, bit-vectors | proved, 0.52 s | proved, 1.59 s |
| `floorMod7`, shipped, as one bit-vector query | unknown after 100 s | unknown after 100 s |

So a search cannot lean on one query for `floorMod7`. The repository proves it lemma by lemma,
written by hand. The fallback here runs every one of the `2^32` inputs, 146 s in Python.

### Forms (i) and (ii): enumeration

| Target | Constants | Length complete | Length reached | Candidates | Passed tests | Time |
| :--- | :--- | ---: | :--- | ---: | ---: | ---: |
| leap | (i) pool, 18 | 3 | 4, in part | 211 million | 0 | 540 s |
| leap | (ii) derived, 28 | 3 | 4, in part | 240 million | 0 | 540 s |
| floorMod 7 | (i) pool, 17 | 3 | 4, in part | 263 million | 0 | 540 s |
| floorMod 7 | (ii) derived, 20 | 3 | 4, in part | 275 million | 0 | 540 s |

The laptop's load average reached 27 during these reruns, so fewer candidates were tried than
an idler machine would try.

Nothing came out, known or shorter. The shipped `floorMod7` is 12 operations, far out of reach.
The leap hash is 3 operations, but its three constants are in neither pool.

### Form (iii): the solver finds the constants, the shape is given

Counterexample-guided: solve for constants that work on a few inputs, check all inputs, add the
input that failed, repeat. Z3 does the solving. The core of `cegis.py`, shortened:

    examples = [(x, ref(x)) for x in start_inputs]
    while time_left:
        word, model = solve(sketch_applied_to(examples))   # the holes are unknown bit-vectors
        if word != "sat":
            return word                  # unsat: no constants exist for this shape
        program = fill(sketch, model)
        x = first_input_where_wrong(program)               # all lanes; 2^32 for floorMod7
        if x is None:
            return program               # then both solvers are asked to prove it
        examples.append((x, ref(x)))

A sketch is a program with holes, for example `mul(x, h0); and(v1, h1); ule(v2, h2)`.

Hints beyond the shapes: in the whole `floorMod7` sketch each mask is tied to its shift count,
and the `0` of the sign test is given.

| Sketch | How much was given | Result | Queries | Time |
| :--- | :--- | :--- | ---: | ---: |
| Leap: every chain of up to 2 ops, then a compare | op list and a length | found | 122 | 79 s |
| Leap: `mul`, `and`, `<=u` | the known shape | found | 58 | 109 s |
| `floorMod7` last step, `g` in 0..32773 | the known shape and the 7 | found | 1 | 2 s |
| `floorMod7` whole, every int | all 12 ops and the 7 | found | 1 | 259 s |

The compare in the chain `mul, and, compare`, each tried on its own:

| Compare | Result | Rounds | Time |
| :--- | :--- | ---: | ---: |
| `==` | refuted: no constants exist | 1 | 0 s |
| `<=u` | found | 58 | 105 s |
| `<u` | found | 63 | 68 s |
| `<` signed | refuted: no constants exist | 57 | 48 s |
| `<=` signed | refuted, by the `<` row (below) | - | - |

What came out:

- **Chains.** `((y * 0x400023d7) & 0xc001f00d) <u 0x1f004`. The multiplier is the shipped one.
  Z3 and cvc5 prove it (0.25 s, 0.46 s), and it is right at all 102,500 years. The chains are
  `mul`, `and`, `xor`, `add` or `lshr` with a constant, then `==`, `<=u`, `<u`, `<` or `<=`.
  They were tried shortest first. 36 shapes before the answer were refuted: no constants exist.
  One, `mul, and, <=u`, was left undecided at 5 s a query. So no chain of fewer than 3
  operations from this list is the leap test.
- **Given shape.** `((y * 0xc00023d7) & 0xc001f00f) <=u 0x1f002`, proved by both.
- **Last step.** `x - ((x * 37450) >>> 18) * 7`, the shipped constants, proved by both.
- **Whole `floorMod7`.** Folds of 24 and 9 bits, `+ 0x4133` for a negative input, then
  `* 0x12493 >>> 19`. The same 12 operations with other constants. Neither solver proves it in
  30 s. It was checked on all `2^32` inputs.

So the fold was not "found" in the sense of item 161: the search filled in a shape a person
wrote. The unsigned compare was found with no shape given beyond a short chain: signed `<` was
on offer and is impossible there. So is signed `<=`: `a <= c` is `a < c + 1` unless `c` is
`0x7FFFFFFF`, where it is always true and so is not the leap rule. Its own run stopped at its
107 s share of the time.

### Form (iii), second method: the solver also finds the wiring

S. Gulwani, S. Jha, A. Tiwari and R. Venkatesan, "Synthesis of loop-free programs", PLDI 2011,
sections 5 and 6. The solver gets a set of components, each usable once, and chooses the line of
each, the source of each input and the value of each constant, by the same counterexample loop.
The code is `comp.py`. It differs from the paper: line numbers are 6-bit vectors, constants sit
on the first lines, equal components are kept in order, and widths were not narrowed. Two more
limits are put in by hand: a shift count must be a constant, and the first operand of `add`,
`mul`, `and`, `xor` and `lshr` may not be one. With the
known constants pinned it finds the known wiring (1.2 s leap, 12.5 s `floorMod7` last step),
so the encoding admits the answers.

"Exact" is the multiset of the known answer. "General" is one library of 11 for every target:
add, sub, and, xor, `lshr`, two `mul`, `<=u` and 3 constants. It was not chosen per target.

| Target and domain | Library | Solver | Result | Rounds | Time |
| :--- | :--- | :--- | :--- | ---: | ---: |
| leap | exact, 6 | Z3 | out of time | 10 | 540 s |
| leap | exact, 6 | cvc5 | out of time | 12 | 541 s |
| leap | general, 11 | Z3 | out of time | 1 | 543 s |
| leap | general, 11 | cvc5 | out of time | 4 | 541 s |
| `floorMod7`, `x <= 32773` | exact, 7 | Z3 | out of time | 1 | 539 s |
| `floorMod7`, `x <= 32773` | exact, 7 | cvc5 | **found, shorter** | 1 | 29 s |
| `floorMod7`, `x <= 32773` | general, 11 | Z3 | out of time | 1 | 539 s |
| `floorMod7`, `x <= 32773` | general, 11 | cvc5 | out of time | 1 | 540 s |
| `floorMod7`, `x <= 163838` | exact, 12 | Z3 | out of time | 2 | 540 s |
| `floorMod7`, every int | exact, 19 | Z3 | out of time | 1 | 539 s |
| `floorMod7`, every int | general, 11 | Z3 | out of time (lacks two ops) | 1 | 539 s |

Growing the leap library one component at a time: `<=u` and the constants alone, then with `add`,
then with `sub` as well, were refuted (0.2 s, 1.2 s, 245 s). With `and` as well it was undecided.
The general set on every int cannot succeed: it has no signed compare for the
sign and no masked add.

No `general` run finished, so those rows say nothing about what exists. On
this hardware and time limit the method is weaker than filling a fixed short shape: the known
leap wiring took 58 rounds and 109 s with the shape given, and did not finish with it free.

### The shorter form that came out

For the last step, on `0 <= x <= 32773`, cvc5 returned, with one component spent on computing a
constant:

    r = (x * 0x24924DE3) >>> 29          // 2 operations; the shipped step has 4

Z3 and cvc5 both prove it on that domain (0.37 s, 0.90 s). It works because `7 = 2^3 - 1`: with
`C` near `2^32 / 7`, the top 3 bits of the low product are the remainder. It is a relative of the
direct remainder of Lemire, Kaser and Kurz that `m9/VARKA-95.md` names and does not use: that
one needs a high half, and here the low product is enough.

With `C = 0x24924925`, the rounded-up `2^32 / 7`, it holds for every `x` up to 178,956,972. Z3
proves that bound (5.9 s) and finds a wrong input one past it. Both solvers prove it for
`x <= 163841`, the most one fold and the sign fix can give (Z3 0.72 s, cvc5 2.68 s;
`step.py`). One 15-bit fold is then enough, instead of two. **This step is by
hand, not from the search:**

    y = (v & 0x7FFF) + (v >>> 15)
    if (v < 0) y += 3
    r = (y * 0x24924925) >>> 29          // 7 operations in all; the shipped form has 12

It equals `Math.floorMod(v, 7)` on all `2^32` inputs (116 s, by the Python evaluator). It is not
benchmarked. No composed proof of the whole exists yet: `floor_mod7.smt2` has the fold and
sign-fix lemmas, but states the `+ 3` without wrap only up to 32770. Fewer operations need not
be faster. It deserves a task of its own: an emit option, a proof and a measurement.

Why the other runs missed it: the given sketches fixed four operations, and the pools held
`0x24924925` but not the shift 29, and were only tried on the whole function.

## Verdict on item 161

**Worth building, in form (iii), for short steps over a stated range.**

| Form | Verdict |
| :--- | :--- |
| (i) small general pool | no: nothing at 3 operations, no hope at 7 or 12 |
| (ii) constants from the divisor | no as it stands: the right rules are the hard part |
| (iii) solver fills a short shape | yes: both leap forms and the last step, in minutes |
| (iii) solver also wires (PLDI 2011) | a side tool: one win in 11 library runs |

What a useful tool would be: cut a lowering at its seams, state the range each step sees, and
ask for a shorter step. Try short shapes with constant holes, and small libraries with a spare
component, under both solvers. cvc5 and Z3 differ enormously here (29 s against over 539 s), so
run both. Item 161's done-when is met only in part: the unsigned compare was found again, the
`floorMod7` fold was not found without its shape.

## Five other named lowerings: what each would need

Item 161 does not name them. These five are my pick from `sql/varka/proofs/README.md`. None was
run.

| Lowering (file) | Lanes | Missing | Proof | Constants | Guess |
| :--- | :--- | :--- | :--- | :--- | :--- |
| Checked add, sub (`narrow_overflow`) | 8, 16 bit | saturating ops | bit-vectors | none | easy |
| Digit check (`decimal_slot`) | 64 bit | 64-bit lanes | bit-vectors | from `p` | easy |
| Bitmap position (`bitmap`) | 64 bit | 64-bit lanes | bit-vectors | 32768, 15 | easy |
| Int division (`int_mulhi_divide`) | 32, 64 | widening | integers | solved magic | hard |
| `HALF_UP` by `10^k` (`decimal_scale`) | 64 bit | carries | integers | reciprocals | very hard |

The last two are hard because a solver did not decide such a division over bit-vectors (item 58),
and the integer statement needs constant multipliers, so constants cannot stay unknown in it.
They would need the constants proposed by testing and then proved.

## Not shown

- Anything about speed on a CPU. No JVM ran.
- That no shorter form exists. Enumeration was complete only to 3 operations, on 64 test lanes,
  and left out the multiply of two lanes. The chain refutations cover only those chains.
- Whether `floorMod7` can be proved in one query over integers, the way item 161 says to state a
  division. The one-query attempt was over bit-vectors.
- That the timings repeat: each run was done once, on a busy laptop.
- Narrower-width synthesis, the paper's speed-up.

## How to rerun

    dev/varka_prove.sh --solver both decimal_sum_chunk.smt2
    python3 ~/varka-ops/spikes/sum-chunk/gen.py <worktree>      # rewrites the proof file

In `~/varka-ops/spikes/lane-search/` (Python 3, no packages; solvers from
`~/.cache/varka-solvers/`):

    python3 calibrate.py 100          # the known forms: evaluator and solvers
    python3 selftest.py               # evaluator against SMT, and the 2^32 check
    python3 comptest.py               # the component encoding admits the known forms
    python3 control.py                # the enumerator finds a fold
    python3 step.py                   # the last step of the 7-operation form
    sh drive.sh                       # enumeration and sketches, 2 at a time (runs.txt)
    sh drive2.sh                      # components (runs2.txt), then recheck.py
    sh pair.sh "<cmd a>" <log a> "<cmd b>" <log b>   # the reruns, e.g. leap-mul-and

Logs are in `logs/` there. The core of the search is one recursion: add one instruction, drop it
if its values on the test lanes already exist, and at the last line compare with the target.
