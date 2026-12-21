# Reading for milestone 10: Rattle, against the verification items

Read on 21 December 2026 at the owner's request: Anthropic's Rattle
(`github.com/anthropics/rattle`, Apache License 2.0, at commit `3237c1496bb7` of 17 December
2026), a Rust-like, dependently typed language whose compiler proves a program correct down to the
bytes of an x86 Linux executable. Rattle calls itself a research preview, not maintained, not
security audited, with known holes it lists; it is read here for its ideas, and nothing in it is
proposed as a dependency.

Six files were read, through the GitHub API, without cloning or building: the top `README.md`,
`rattle/docs/THREAT_MODEL.md`, the READMEs of three examples (`rattle/examples/exprc`, `zlib` and
`ray_tracer`), and the listing of `skills/`. Every claim carries how it was checked:

* **[R]** read in one of those files, as the file states it; Rattle's own claims, not checked here;
* **[V]** read in Varka's record at `origin/master`;
* **[I]** this note's inference.

## 1. What Rattle does

**Contracts and twins** [R]. A function carries `requires` and `ensures` clauses written in AnTT,
Rattle's proof assistant. A contract that needs a function's meaning names its *twin*, an AnTT copy
of it; the twin is not trusted, because the function's own contract states that it computes the
twin, so a twin that disagrees fails to prove.

**The specification is an interpreter** [R]. The verified compiler of `exprc` compiles a small
expression language over 64-bit integers to an x86 executable. Its whole correctness claim is one
contract: the emitted file, when Linux runs it, prints what the interpreter returns. The zlib
example does the same with a 500-line reference decoder written from the RFCs; three
implementations, one with inline AVX-512 assembly, meet it, and decompress about 1.5 times as fast
as libdeflate in the authors' preliminary benchmark.

**From real numbers to floating point** [R]. The ray tracer's specification is an idealised
renderer over the reals with a stated geometric tolerance; one theorem says it converges to the
rendering equation, another that each floating-point, SIMD and threaded implementation refines it.

**A stated trusted base** [R]. `THREAT_MODEL.md` says what a verified build guarantees (no
undefined behaviour, `main`'s contract, termination where `main` is total), what it does not
(time, memory, side channels), and lists what is trusted: the proof checker, the front end that
lowers source to MIR, the definitions and theorem statements, the x86 and Linux model, which is
"tested (often on an emulated processor) but not proven to match real systems", the driver, the
bootstrap and the build. It ends with the known holes and the known front-end miscompilations.

**Skills for models** [R]. `skills/` holds two skills in the Agent Skills format, one for Rattle and
one for AnTT, which the README tells a user to give the model that writes the code.

## 2. Where the proof chain can end for Varka

Rattle's proofs reach the executable's bytes because Rattle owns its backend and proves each pass,
against a model of x86 and Linux that is tested, not proved [R]. Varka owns its backend too: the
emitter writes the JVM bytecode of each kernel class, calls into the Vector API included [V]. So the
same chain can reach the bytecode Varka emits: the reference evaluator is the specification, and the
claim is that the emitted class computes what the evaluator computes, for every input [I]. What sits
below the bytecode - HotSpot's interpreter and C2, the Vector API's intrinsics, the host's `Math` -
is Varka's trusted base, in the place Rattle's x86 model holds in its own: a model of it can be
tested against the real JVM, as Rattle tests its x86 model against processors, but not proved [I].
`m10/SCOPE.md` item 58 named HotSpot that trusted base [V], and row 396's wrong answers came from
C2-compiled kernels (`m8/PLAN.md` row 396) [V], which is why the line is drawn under the bytecode
and not under the machine code [I].

What the chain needs that Varka lacks is a formal semantics of the bytecode and the Vector API
calls it emits: the counterpart of Rattle's MIR semantics and x86 model, scoped to the subset the
emitter writes. That is item 90 [V]. Rattle's proved inline AVX-512 assembly has no counterpart,
since Varka writes none [I].

## 3. Four ideas for Varka

**3.1 The trusted base and the known holes, beside the verification counts** (extends an existing
section) [I]. `docs/sql-varka.md` section "How each row is verified" already says what each kind of
`verified` field means and carries generated per-type counts; across `coverage.json`'s 1,089
expression rows the field reads differential 851, proof 99, rendered 52, refinement 32, exhaustive
31 and owed 24 [V]. What it lacks is Rattle's other half: what each kind assumes, and what no row
reaches. The section would say, for each kind, what it rests on, read suite by suite
rather than by kind: the proved rows on the IR's semantics as the rendered SMT-LIB states them; the
exhaustive rows on whichever oracle their suite compares with, Spark's row engine for many of them
("floor and ceil of a double are Spark's", "factorial is Spark's table") and the reference evaluator
for others; the differential rows on the generators' reach and Spark's row engine; the sampled
floating casts on their regions; every kind on the emitter writing what the IR says (not proved
today), and on HotSpot, C2, the Vector API's intrinsics and the host's `Math` beneath the bytecode.
It would list the known holes as Rattle does: C2's (row 396), the decline paths that are tested and
not proved, the opt-in ULP mode. This is the cheapest of the four, needs no new tool, and sharpens
the "how it is known" half of the milestone 8 post (`m8/PLAN.md` 1.1 item 7) [I].

**3.2 The interpreter as an intermediate specification** (extends items 58 and 90) [I]. Varka's
contract is the same answer as vanilla Spark, or a decline (item 58) [V]. `exprc`'s one-line theorem
fits the half of it below the IR: a kernel that does not decline answers what
`VarkaReferenceEvaluator`, shared by the emitter tests and the IR fuzzer, answers on every input,
and row 276 holds the evaluator to Spark's interpreter by differential test (`m7/PLAN.md` row 276)
[V]. A proof against the evaluator therefore inherits that test, and the decline paths stay outside
it [I]. Today the proofs are per rule, rendered from the code by `VarkaProofFiles`, and 32 coverage
rows are proved as a refinement [V]. Stated as Rattle states `exprc`'s theorem, the claim is about
the emitted class: under item 90's semantics of the emitted bytecode and Vector API calls, the class
refines the evaluator. That is translation validation, which `READING_LAYOUTS.md` 3 already read
against item 90 from Necula (PLDI 2000) [V]; Rattle adds a working example of that shape at a whole
compiler's scale, and the twin as a way to keep the specification honest without trusting it [I].

**3.3 Equal operation sequences as a proof that a port equals its source** (joins item 36 and
vfdlibm's proofs) [I]. IEEE 754 arithmetic is deterministic, so a vector port that performs the same
operations as its scalar source, in the same order, answers the same bits for every input, given
three assumptions to state: no fused multiply-add where the source has none (the emitter does emit
`fma` today, so the check must show the port's path holds none, not assume it), lane-wise blends and
masks that pick, per lane, the branch the scalar source would take, and table gathers that read the
source's tables. A symbolic comparison under those assumptions would prove "port equals its source"
for all inputs [I]. For the functions Spark sends to `StrictMath`, fdlibm's Java port (`exp`, `log`,
`log10`, `log1p`, `pow`, `asin`, `atan` and the others of `m8/POST_MATH_HOST.md` figure 62), that
proof against the fdlibm source gives Spark parity directly, and their sampling could shrink to a
test of the assumptions [I]. For those Spark sends to `Math` (`sin`, `cos`, `tan`, `tanh`, `cbrt`
and their reciprocals), it does not: `Math` is HotSpot's stub, which differs from fdlibm on some
inputs (21,203 of 1,048,576 `sin` inputs on the laptop, the same figure) [V], so row 774's ports,
sampled against `Math`, keep that sampling as what parity rests on [I]. Rattle's ray tracer shows
the larger form, a refinement from the reals to floating point; Varka needs only the bit-for-bit one
[I].

**3.4 Skills for the models that build Varka** (joins milestone 9's G5 and row 658) [I].
`sql/varka/skills/` holds lessons, each a sentence a section [V], not recipes a model follows.
Two or three skills in the Agent Skills format, "add a function to the census and a kernel" and
"port an fdlibm function with its pair", would hand milestone 9's cheaper models the steps row
658's template and oracle check.

## 4. What it changes in the record

Nothing is filed by this note. Items 36, 58 and 90 point here. If the owner takes 3.1, it extends
`docs/sql-varka.md` "How each row is verified", written from the record; 3.2 stays inside item 90 and
3.3 inside item 36; 3.4 goes to row 658's design.
