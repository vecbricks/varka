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

## 2. Where the proof chain ends, and why most of it does not transfer

Rattle's proofs reach the executable's bytes because Rattle owns its backend and proves each pass
[R]. Varka emits Java bytecode and hands it to HotSpot; `m10/SCOPE.md` item 58 named HotSpot the
trusted base no proof reaches [V], and row 396's wrong answers came from C2-compiled kernels, not
from Varka's lowerings (`m8/PLAN.md` 14.3) [V]. So the end-to-end half of Rattle, its verified
backend, its x86 model and its proved AVX-512 assembly, has no counterpart Varka could build
short of owning a code generator [I]. What transfers is the shape of the claims above the backend.

## 3. Four ideas for Varka

**3.1 A statement of what Varka's guarantees assume** (new) [I]. Varka has no page that says what
is proved, what is tested and what is trusted. `coverage.json` holds 1,089 expression rows whose
`verified` field reads differential 851, proof 99, rendered 52, refinement 32, exhaustive 31 and
owed 24 [V]. A page in Rattle's form would say, for each kind, what it rests on: the proved and
exhaustive rows on the IR's semantics as `VarkaReferenceEvaluator` and the rendered SMT-LIB state
them, and on C2, the Vector API's intrinsics and the host's `Math` beneath them; the differential
rows on the generators' reach and Spark's row engine as the oracle; the sampled floating casts on
their regions. It would list the known holes as Rattle does: C2's (row 396), the decline paths
that are tested and not proved, the opt-in ULP mode. This is the cheapest of the four, needs no
new tool, and sharpens the "how it is known" half of the milestone 8 post (`m8/PLAN.md` 1.1
item 7) [I].

**3.2 The interpreter as the one specification** (extends items 58 and 90) [I]. `exprc`'s
one-line theorem is Varka's claim already in another form: a kernel answers what
`VarkaReferenceEvaluator`, shared by the emitter tests and the IR fuzzer, answers on every input
[V]. Today the proofs are per rule, rendered from the code by `VarkaProofFiles`, and 32 coverage
rows are proved as a refinement [V]. Stating each of the eight lowerings as a refinement of the
evaluator is translation validation, which `READING_LAYOUTS.md` 3 already read against item 90
from Necula (PLDI 2000) [V]; Rattle adds a working example of that shape at a whole compiler's
scale and the twin as a way to keep the specification honest without trusting it [I].

**3.3 Equal operation sequences as a proof of equal bits** (extends item 116 and vfdlibm's
proofs) [I]. IEEE 754 arithmetic is deterministic, so a vector port that performs the same
operations as its scalar reference, in the same order, with no fused multiply-add, answers the same
bits for every input. Varka's ports of fdlibm and of Intel's `s_sin.S` and `s_cos.S` are held today
by sampling: millions of inputs, a billion for row 774's ports [V]. A symbolic comparison of the
two operation sequences, under the stated assumption, would turn the sampling into a proof for all
inputs and leave the sampling as the test of the assumption. Rattle's ray tracer shows the larger
form, a refinement from the reals to floating point; Varka needs only the bit-for-bit form,
which is simpler [I].

**3.4 Skills for the models that build Varka** (joins milestone 9's G5 and row 658) [I].
`sql/varka/skills/` holds lessons, each a sentence a section [V], not recipes a model follows.
Two or three skills in the Agent Skills format, "add a function to the census and a kernel" and
"port an fdlibm function with its pair", would hand milestone 9's cheaper models the steps row
658's template and oracle check.

## 4. What it changes in the record

Nothing is filed by this note. Items 58, 90 and 116 point here. If the owner takes 3.1, it is a
page in `docs/` or beside `sql/varka/AGENTS.md`, written from the record; 3.2 and 3.3 stay inside
items 90 and 116; 3.4 goes to row 658's design.
