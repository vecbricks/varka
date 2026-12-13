# VARKA-785: ceiling arms for the haversine benchmark

## 1. Where this came from

Row 785 (VARKA-785) of `m8/PLAN.md`, held on plan branch `varka-783-784-plan` and not yet on
master, filed on 13 December 2026 from part 770b's haversine runs (#2163): on
x86 Varka's kernel loses to stock Spark on the query (EPYC 7763 world class 89.7 ns stock, 103.1
per-lane `atan2`, 94.6 `atan2` port; EPYC 9V45 58.6, 85.8, 68.1; Arm 62.3, 63.8, 53.8), and the
query's cost sits in four `sin`/`cos` calls and one `atan2` that stay per-lane. Before any fix is
built (VARKA-784's scalar strip, a vector `sin`/`cos` port, a wider or narrower species), arms in
the benchmark say how far each could go.

## 2. The admission check, done

What has to be true: each arm that claims Spark's bits has them on every row, and each arm that
does not says by how much. The check is `VarkaHaversineBenchmark`'s own, over the 8,192 rows of
each of its two classes, run before timing and in the dry run: raw bits against stock Spark's
projection. A kernel, the scalar strip and the `Math` loop fail the run on one differing row;
the others count their differing rows and the largest distance in ulps (the integer distance
of the two doubles' bit patterns ordered by value). The laptop's dry run (section 9) is the
check's first reading.

## 3. The design

### 3.1 The arms

All in the benchmark class, over the preferred species (the kernels' own width; no hand arm runs
where the two differ), reading the class's `double[]` columns:

- **(a) scalar strip prototype**: per strip of 512 rows (four `double[]` of 4 KB, 16 KB for L1)
  the vector parts write the arguments of `sin` (two arrays) and `atan2` (two) with vector
  stores; four tight scalar loops of `Math.sin`/`Math.cos` and one of `Math.atan2` run over them;
  the next vector part loads the results. The `cos` arguments are the input columns, read in
  place. The same functions on the same values as stock: bits required equal.
- **(b) vfdlibm vector `atan2`** (`VFdlibm.atan2`; vfdlibm has no `sin` or `cos`): `sin` and
  `cos` a lane at a time as the kernel does them, `atan2` the library's vector port. Bit-exact to
  `StrictMath.atan2`; reported, not required, since it equals stock only where `Math.atan2` and
  `StrictMath.atan2` agree on the inputs. Its bodies need
  `-XX:CompileCommand=inline,io.github.vecbricks.vfdlibm.*::*`, as the hyperbolic benchmark.
- **(c) scalar `StrictMath` loop**: stock's form with `StrictMath` calls, no row; counted
  against stock's `Math` bits. With it, **a `Math` loop** of the same shape as a control that
  separates the loop from the projection's row writes (required equal).
- **(d) Vector API `lanewise`** `SIN`, `COS`, `ATAN2` throughout: fast, not bit-exact, labelled
  so in its name and its exactness line.
- **(e) 256-bit species on a 512-bit host**: the existing two Varka arms emitted with
  `withLanesOverride(4)`, present where the host's species is wider than 256 bits. On a 512-bit
  host the dispatch needs no flag for these; `-XX:MaxVectorSize=32` instead moves the whole
  class, hand arms and arms 2 and 3 included, to 256 bits, which is the 9V45 `=32` run.

Every arm settles before timing: a kernel on the tier witness as before, a hand arm on drive
times (the witness has no loop to name in it), with the tier of its method read from the code
list for the note. An arm that does not settle is left out and says so.

### 3.2 What is deliberately unchanged

The three existing arms and their labels, the inputs, the emitter and every main-source file.

## 4. Files

| file | what |
|---|---|
| `sql/catalyst/src/test/java/org/apache/spark/sql/VarkaHaversineBenchmark.java` | the arms, the exactness lines, the settle of a hand arm |
| `sql/varka/plans/m8/VARKA-785.md` | this plan |

## 5. Tests, and what each is for

None new. The benchmark's own check is the test (section 2); its dry run is how it runs
without timing.

## 6. The measurement

`benchmark.yml`, `class=VarkaHaversineBenchmark`, `pr=<n>`, `jdk=25`, each with
`extra-java-options` carrying `-XX:CompileCommand=inline,io.github.vecbricks.vfdlibm.*::*`:

1. EPYC 7763: `expected-cpu="AMD EPYC 7763"`.
2. EPYC 9V45 at `-XX:MaxVectorSize=64`, and again at `=32`.
3. Arm: `runner=ubuntu-24.04-arm`.

### 6.1 Predictions, registered before the run

1. The scalar strip beats the per-lane call arm on x86 by more than the port arm does, since
   its calls run in tight loops; it is the ceiling of VARKA-784.
2. Vector API `lanewise` is the fastest arm on x86 and is not bit-exact.
3. On the 9V45, `=32` narrows the gap to stock, since a 512-bit mask on `atan2`'s per-lane
   fallback costs more than the wide arithmetic saves.

## 7. Risks

1. A hand arm's loop is not the kernel's code: it bounds the idea, not the emitter's result.
2. The strip's scratch and the inputs share L1; the 512 is a first guess, not a sweep.
3. The vfdlibm arm without the inline flag times boxing; the dispatch lines carry the flag.

## 8. Sequencing

One commit, the arms and this plan. The row's committed runs come from the dispatches above.

## 9. Outcome

Laptop dry run (AVX-512, 8 lanes), no timings: all arms settled on both classes. Exact on every
row: both kernels, both at 256 bits, the strip, vfdlibm `atan2` and the `Math` loop. `StrictMath`
loop: 436 of 8,192 rows differ (world), 91 (nearby), at most 6 and 2 ulps. `lanewise`: 1,155 and
1,799 rows, at most 6 and 3 ulps. At `-XX:MaxVectorSize=32` (4 lanes, no 256-bit arm): the same
exact set; `StrictMath` the same counts; `lanewise` 1,154 and 1,799 rows, at most 2 ulps both.
Timed runs: not yet.
