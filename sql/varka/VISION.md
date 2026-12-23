> **Status (VARKA-14).** This document is the architectural source of truth: the mission,
> principles and stack below still govern the code. Its scope and next-steps sections,
> written before implementation started, are historical - the live roadmap is
> `sql/varka/plans/`: `m1/PLAN.md` (the date MVP, done), `m2/PLAN.md`
> (the fused vector loop, done), `m3/PLAN.md` (reach, done), `m4/PLAN.md`
> (the date family and the emitter under it, done), `m5/PLAN.md` (64-bit lanes and
> TIME, done), `m6/PLAN.md` (the compiler's foundation, closed 3 October 2026),
> `m7/PLAN.md` (trust and maintainability, closed 18 October 2026), `m8/PLAN.md` (every
> numeric and temporal type, closed 23 December 2026), `m9/PLAN.md` (every timestamp in every
> time zone, opened 25 November 2026) and `m10/SCOPE.md` (coverage - what the benchmark
> corpora say is missing); `plans/README.md` names the milestone in flight, and
> `CHANGELOG.md` at the repository root records each milestone's close.
> Sections 7 and 12 carry their own status notes; `docs/sql-varka.md` describes what is
> actually built. Section 13 answers the whole-stage charter question (VARKA-22).

## 1. Core Mission

Eliminate runtime compilation overhead (string parsing, AST generation) and unlock SIMD hardware capabilities (AVX-512, ARM SVE) without breaking compatibility or stability. The system must be a **drop-in, zero-risk replacement** for the existing engine.

---

## 2. Architectural Principles (Non-Negotiable)

> **Status (VARKA-22).** Principle 2's "the generated class" and "within the same method"
> describe the charter's end state, not the shipped engine: today Varka is the columnar
> fast path *beside* whole-stage codegen (its nodes are not `CodegenSupport`, and
> whole-stage generation splits at the boundary - `docs/sql-varka.md`). Section 13 states
> the charter decision. Principle 3's per-task loader became the bounded shape cache in
> VARKA-18; the unload guarantee is per eviction, proven the same way.

1. **Zero-Risk Fallback (The "Ghost" Janino):** The system never pre-generates Janino strings. If bytecode generation fails, it *lazily* generates the Janino string, compiles it, caches it, and retries. The user job never crashes.
2. **Granular Degradation:** Failure of a single column or complex operation does NOT revert the entire `WholeStageCodegen`. The generated class will use SIMD for the supported columns and scalar loops for the unsupported ones within the same method.
3. **Metaspace Safety:** Generated classes are loaded via a dedicated `VarkaClassLoader` scoped to the Spark task, ensuring classes are unloaded upon task completion, preventing long-term Metaspace bloat.
4. **No "Dual Generation" Overhead:** On the happy path, we generate zero strings for the execution logic. The Java string representation is created *only* during the fallback path.
5. **Arrow-Native Memory:** Data comes from `ArrowColumnarBatch`. We map `ArrowBuf` directly to Panama `MemorySegment` (zero-copy, off-heap). We never convert to heap objects for processing.
6. **Hardware Alignment:** Memory buffers are 64-byte aligned (cache-line friendly) to maximize CPU prefetching.

---

## 3. Technology Stack (MANDATORY)

| Component | Specification |
| :--- | :--- |
| **Language** | **Scala** (Dispatcher / Catalyst Hooks). <br> **Java 25** (Isolated Performance Engine). |
| **Bytecode Generation** | `java.lang.classfile.*` (JEP 484). **No** `asm` or external bytecode libraries. |
| **SIMD** | `jdk.incubator.vector.*` (IntVector, FloatVector, VectorMask, VectorSpecies). |
| **Memory** | `java.lang.foreign.MemorySegment`, `Arena` (Project Panama). |
| **Runtime Linking** | `java.lang.invoke.MethodHandles`, `LambdaMetafactory` (strictly for external UDFs only). |

---

## 4. Data Model: VarkaMorsel (Arrow Integration)

The engine operates on `ArrowColumnarBatch` vectors. We map the buffers to memory segments.

**Mapping Process:**
```java
// DateType Column
ArrowBuf dataBuffer = vector.getDataBuffer();   // Ints (4 bytes each)
ArrowBuf validityBuffer = vector.getValidityBuffer(); // Bitmask (1 bit per row)

MemorySegment dataSeg = MemorySegment.ofAddress(dataBuffer.memoryAddress())
    .reinterpret((long) rowCount * 4L);
MemorySegment validitySeg = MemorySegment.ofAddress(validityBuffer.memoryAddress())
    .reinterpret((long) (rowCount + 7) / 8L);
```

**Buffer Rules:**
- **Validity Buffer:** 1 bit per row (byte-aligned for SIMD loads).
- **Data Buffer:** Primitive layout (e.g., `JAVA_INT` for dates).
- **Alignment:** Buffer start addresses must be 64-byte aligned (guaranteed by Arrow's allocator).

---

## 5. The 3-Tier Execution Pipeline (Refined)

- **Tier 1 (Caching):** Structural hash of the Catalyst plan. Constants (like `days=5`) are passed as runtime arguments, not inlined into the plan hash.
- **Tier 2 (MethodHandles - RESTRICTED):** Only used for external Vectorized UDFs (user-provided lambdas). Core Catalyst expressions bypass this completely to avoid C2 inlining depth limits.
- **Tier 3 (Class-File API - PRIMARY):** The main workhorse.
  - **NOP Fast Path:** If the generated bytecode snippet fits the adaptive threshold (see Section 6), `System.arraycopy` overrides pre-allocated NOP slots in a template class.
  - **Class Rebuild Slow Path:** If the snippet is too large, the engine fully rebuilds the class.

---

## 6. Critical Configuration Flags

| Config Key | Default | Description |
| :--- | :--- | :--- |
| `spark.sql.codegen.varka.enabled` | `true` | Master switch for the engine. |
| `spark.sql.codegen.varka.patch.threshold` | `64` | Max bytecode size for NOP Fast Path (bytes). |
| `spark.sql.codegen.varka.fallback.ghost.enabled` | `true` | Enable lazy Janino generation on failure. |

**Why 64 bytes and not 128?** Empirical data shows that simple vectorized operations with mask handling easily exceed 80 bytes. A conservative threshold ensures the Fast Path is actually hit reliably, preventing unpredictable slowdowns for slightly complex queries.

---

## 7. MVP Implementation Scope

> **Status:** the MVP shipped as milestone 1. Milestone 2 went past this scope: the
> per-op dispatchers gave way to a fused vector loop emitted from an expression IR
> (nested chains, cross-output DAG-CSE, predicated `CASE WHEN`/`IF`, `greatest`/`least`,
> `dayofweek`/`weekday`, partial eligibility with zero-copy forwarding). The supported
> surface at any moment is `docs/sql-varka.md`'s, not this section's.

We are currently implementing the **Date/Time MVP**.

**Supported Expressions:**
- `DateAdd(startDate: Date, days: Integer) -> Date` (SIMD Int Addition).
- `DateSub(startDate: Date, days: Integer) -> Date` (SIMD Int Subtraction).
- `DateDiff(endDate: Date, startDate: Date) -> Integer` (SIMD Int Subtraction).

**Explicitly OUT OF SCOPE (MVP):**
- `CalendarInterval` (months, years). We strictly process integer day offsets.
- Strings, Decimals, Complex Nested Types.

---

## 8. Component Layout & Implementation Hints

### 8.1. Isolated Java Engine (Package: `org.apache.spark.sql.varka.vector`)
- **File:** `DateVectorOps.java`
- **Methods:** `vectorAddDays`, `vectorDateDiff`.
- **Implementation Pattern:** Load `MemorySegment` via `ofAddress`. Use `SPECIES.loopBound(length)` for the vector loop, and a **strict scalar tail** for the remainder (avoids unaligned memory exceptions).
- **Validity Mask Handling:** For `DATEDIFF`, we must combine two validity masks using `VectorMask.and()` to ensure we don't read null values from either column.

### 8.2. ClassLoader (Package: `org.apache.spark.sql.varka.execution`)

> **Status (VARKA-22).** Superseded twice: the loader is Java (`VarkaClassLoader.java`),
> and since VARKA-18 its owner is an entry of the bounded `VarkaShapeCache` - released on
> cache eviction, not task completion - so one loaded class serves every task of a shape.

- **File:** `VarkaClassLoader.scala`
- **Lifecycle:** Instanced per `WholeStageCodegen` task. Bound to `TaskContext`.
- **Release:** Called in `TaskCompletionListener` to clear references and allow GC.

### 8.3. Catalyst Hooks (Scala)

> **Status:** this hook shipped in milestone 1 and was retired in VARKA-17 once the
> fused loop had replaced it. Eligibility and compilation live in
> `VarkaExpressionCompiler`, which the columnar rule and the evaluator share; the
> expressions carry no Varka trait and `genCode` is untouched.

- **Trait:** `ClassFileCodegenSupport`.
- **Patched Expressions:** `DateAdd`, `DateSub`, `DateDiff`.
- **Key Action:** Override `genCode`. We **do not** call `doGenCode`. Instead, we append the expression to a list inside `CodegenContext` for later bytecode assembly.
- **Bytecode Emission:** Use `invokestatic` to call `DateVectorOps.vectorAddDays`. The method signature requires the exact primitive stack order.

### 8.4. CodeGenerator Assembly (Scala)
- **File:** `CodeGenerator.scala`
- **Hook:** In `doCompile`, check `ctx.isClassFileGenEligible`.
- **Assembly:** If eligible, assemble the bytecode using the Class-File API. If an exception occurs, generate the Janino string *at this moment* (Ghost fallback) and cache it.

---

## 9. Testing Strategy

1. **Differential Testing (Correctness):**
   - Run the same query with `spark.sql.varka.enabled=false` and `true`.
   - Assert `checkAnswer` passes.
   - Use the built-in Spark `QueryTest` infrastructure.

2. **Performance Benchmarking (JMH):**
   - Isolated benchmark for `DateVectorOps` (Java side) comparing against scalar Java loops.
   - Integrated benchmark (Spark side) comparing Varka against Janino for 1k to 10M row datasets.
   - Metrics: Generation Time (microseconds), Throughput (rows/sec).

3. **Metaspace Stress Test:**
   - Run 10,000 unique `SELECT DATE_ADD(...)` queries in a loop.
   - Monitor Metaspace usage via JVM MXBeans. Ensure usage plateaus (unloading works).

---

## 10. JVM & Deployment Requirements

**Build:** Maven/Gradle with `maven.compiler.release=25`.
**Runtime:**

```bash
spark-submit \
  --conf spark.executor.extraJavaOptions="--add-modules jdk.incubator.vector" \
  --conf spark.driver.extraJavaOptions="--add-modules jdk.incubator.vector" \
  --class ...
```

**Memory:** Executors require off-heap memory allocation (Panama) - ensure `spark.executor.memoryOverhead` is sufficient (test with +1-2GB).

---

## 11. Risk Matrix (Active Concerns)

| Risk | Trigger | Mitigation |
| :--- | :--- | :--- |
| **C2 Inlining Limit** | Deep `MethodHandle` chains. | **Action:** Restrict MethodHandles to UDFs only. For internal logic, always use Class-File API. |
| **Metaspace OOM** | High query diversity generating too many classes. | **Action:** Enforce `VarkaClassLoader` release. Add `-XX:MaxMetaspaceSize=512M` as a safety net. |
| **Fast Path Failure** | Generated expression > 64 bytes. | **Action:** Log warning, use Slow Path (Class rebuild). Ensures no correctness failure, only slight latency increase. |
| **Arrow Format Changes** | Spark upgrades change Arrow buffer layout. | **Action:** Isolate buffer extraction logic in `VarkaMorsel.extractSegments()`. |

---

## 12. Next Steps for the AI Assistant (Me)

> **Status:** this list is done or superseded (step 6's `JavaClassFileEngine` was built,
> never routed, and deliberately deleted in milestone 2 - `VARKA-9.md` section 5.4).
> The steps since are milestones 3 to 8, all closed (`m3/PLAN.md` to
> `m8/PLAN.md`, and `CHANGELOG.md`; milestone 8 added the numeric and temporal types);
> milestone 9 (`m9/PLAN.md`) adds the timestamps with a time zone, and `m10/SCOPE.md` scopes
> benchmark coverage beyond that. Which milestone is in flight is in `plans/README.md`.

When proceeding to implementation:
1. **Write `VarkaMorsel`:** Helper to map `ArrowVector` to `MemorySegment`.
2. **Write `DateVectorOps`:** Pure Java static methods with `IntVector` loops.
3. **Write `VarkaClassLoader`:** Manages class definition and release lifecycle.
4. **Patch `CodegenContext`:** Add the expression registry.
5. **Patch `DateAdd`:** Implement `ClassFileCodegenSupport`.
6. **Write `JavaClassFileEngine`:** Assemble the final `GeneratedClass` using `ClassFile.of().build()`.
7. **Implement Ghost Fallback:** Lazy Janino generation in `doCompile`.

*This document serves as the single source of truth for architectural decisions to maintain context during iterative development.*

---

## 13. The Whole-Stage Charter (VARKA-22)

Answered in VARKA-22, by the project owner's decision: **whole-stage code generation
stays in Varka's charter** as an eventual goal - the mission's "eliminate runtime
compilation overhead" is not narrowed to projections. The honest present, so this
section is never read as delivered:

- Nothing built through milestone 2, and nothing planned through milestone 6, generates
  the whole-stage class. Today's engine is the columnar fast path beside whole-stage
  codegen, and the 64 KB method limit the original design cites is not yet addressed by
  any shipped code (`m2/PLAN.md` records this explicitly).
- The price of full ownership is measured, not guessed: the milestone-6 census
  (`m10/SCOPE.md`) counts ~400 expression classes, ~17 whole-stage operators and
  seven generators that exist to produce and compare `UnsafeRow` - which Varka does not
  produce - between here and retiring Janino.
- When the whole-stage generator is built, it starts from the vector IR and
  `VarkaLoopEmitter`, not from a new representation (milestone 3's closed item 9), and
  the 64 KB method limit enters scope at that point - the emitter's sibling-methods
  discipline (`GROUP_BUDGET`) is already the shape of the answer.

Until a milestone plans that work, the ghost fallback and the columnar fast path remain
the engine's shipped identity, and `docs/sql-varka.md` remains the statement of what is
actually built.

## 14. Prior art

Vectorising Spark's expression evaluation inside the JVM has been tried before,
and a reader arriving here should be able to find out what those attempts
learned. Two are on the record, and this engine is closer to the second than to
the first.

**Kazuaki Ishizaki (IBM Research Tokyo), "Enabling Vectorized Engine in Apache
Spark", DAIS 2021.** A prototype that made Catalyst's generated code call the
Vector API inside the columnar batch loop instead of evaluating a row at a time,
alongside SIMD experiments on BLAS routines and sort. It vectorised addition and
multiplication over floats and measured about 1.7x end to end against 2.8x in
the pure-SIMD nano-benchmark; SIMD comb sort lost to scalar radix sort, and the
exchange dominated the sort anyway. Its two conclusions read as a description of
what this project later measured on its own: "to vectorize computation is
effective... to use SIMD is also effective, but not huge improvement", and "the
interface between computation units is important for performance". VARKA-62 put
the 512-bit datapath's share of Varka's speedup at about 1.14x, with the rest
coming from the loop shape - no per-row objects, no megamorphic calls, no
branches - and the read-back floor at the columnar-to-row boundary is the
subject of `m10/SCOPE.md` items 13 and 14. The deck also reports the
Vector API losing to JNI by an order of magnitude on `daxpy` on the JDK 16 of
its day; the kernels here run on JDK 25, where the intrinsics that were missing
then exist, and `SKILLS.md` records where they still do not (the long-to-double
casts under AVX2, found in milestone 5's planning).

**"Vectorized Query Execution in Apache Spark at Facebook" (2019)**, cited by
that deck as the earlier attempt: a batch-at-a-time evaluator inside Spark's
row engine.

**Shen, Xiong and Jiang, "Using Vectorized Execution to Improve SQL Query
Performance on Spark", ICPP 2021.** The third attempt, read on 16 September
2026 (`m10/SCOPE.md`, item 25): a whole-engine fork of Spark 2.4 in
Java that relies on the JIT for any SIMD, with no Vector API and no fused
expression loop, and vectorised shuffle, sort and aggregation beside project and
filter. Its own decomposition is the useful result: plain X100-style
vectorisation on Spark was slower than whole-stage codegen on 21 of 22 TPC-H
queries, and the gain it did report came from the shuffle format and
cache-aware operators. That is the published reason this engine's numbers
separate the kernel from the boundary, and why a vectorised evaluator alone,
without emitted lanes, was never going to be the answer on the JVM.

**Outside Spark: Gandiva, Apache Arrow's expression compiler
(`arrow/cpp/src/gandiva`).** The closest architectural relative this engine has -
a per-expression compiler producing native code over Arrow buffers - and a
survey of it on 16 September 2026 found the two had made the same decisions
independently. Its decomposer splits every expression into a value expression
and a list of validity sources (`expr_decomposer.cc`), ANDs the validity
bitmaps word by word outside the per-record loop (`bitmap_accumulator.cc`),
keeps intermediate validity in clear-only bitmaps pre-filled with ones, and
classifies every function as null-if-null, null-never or null-internal to decide
whether validity is merged, dropped or written to scratch (`native_function.h`);
error-capable functions are invoked only when all their arguments are valid, so
garbage in a null slot cannot raise. That is this engine's validity-word algebra,
its `IsNotNull` and `make_date` cases, and its guards' exclusion of null lanes,
arrived at twice. Its month arithmetic clamps to the month's end and its
truncation floors negative epochs (`precompiled/time.cc`), both of which the
differential holds this engine to; its calendar decomposition is the same
civil-from-days. Where the two part is instructive. Gandiva's vectorisation is
LLVM's auto-vectoriser over the scalar loop it emits (`engine.cc` schedules
`LoopVectorize` and `SLPVectorizer`); on the JVM that bet does not pay, which the
AVX2 investigation showed, and explicit Vector API emission is the answer this
platform needs. Gandiva aborts the batch on the first error, division by zero
included, with no fallback; here a failure declines the batch to the row engine.
And Gandiva has no differential oracle, no fuzzer and no committed benchmarks.

**Outside Spark: Trino (`core/trino-main/src/main/java/io/trino/sql/gen`).** The
JVM engine nearest to this one in situation, surveyed on 16 September 2026
(`m10/SCOPE.md`, item 19). Its columnar filter path generates a class per
filter with a null-checking loop and a bare one chosen per batch on
`mayHaveNull`, runs conjuncts in an order learned from time per row eliminated,
reorders only terms that cannot fail, evaluates a dictionary once and reuses the
answer, and compacts nullable columns with `compress` behind a CPU-flag gate
because the JDK cannot say whether `compress` is native or emulated. Every one of
those is a decision this engine also made, or one it has now recorded. Where the
two part: Trino requires the Vector API at startup and uses it for Parquet
decoding and serialisation, but its filter loops are scalar bytecode left to
C2's auto-vectoriser, the same bet as Gandiva's, and its calendar functions run
row by row over Joda. The evaluator that emits lanes is the step neither took.

**Outside Spark: DuckDB (`src/execution/expression_executor`).** Surveyed on 16
September 2026 (`m10/SCOPE.md`, item 20). An interpreter over precompiled
templates with no explicit SIMD in its source, it makes the same structural
choices in a different medium: validity in sixty-four-bit entries with a bare
loop for an all-valid entry and a skip for an all-null one, comparisons that
produce selections rather than booleans, a filter whose output is a slice rather
than a copy, and conjunct order learned at run time by trial swaps, disabled the
moment a term can throw. Where it is ahead is the optimizer: a monotone function
of a column compared with a constant is rewritten into a range on the column by
bisection, and statistics that rule out overflow swap the checked kernel for the
unchecked one. This engine has the second of those in scope and should take the
first.

**Outside Spark: DataFusion (`datafusion/physical-expr`, `datafusion/spark`).**
Surveyed on 16 September 2026 (`m10/SCOPE.md`, item 21). An interpreter
over Arrow arrays in Rust whose kernels are arrow-rs's, and the home of Comet's
Spark-compatible functions, so the nearest published attempt at this engine's
contract. It short-circuits `AND` and `OR` per batch and narrows to the rare
side behind a measured threshold, compiles `CASE` into one of five shapes, and
declares the preimage of `year` so that `year(d) = 2021` becomes a range on `d`,
citing ClickHouse as the origin. What it has that this engine does not is an
interval lattice run in both directions: bottom-up to bound an expression, as
VARKA-84's analysis does, and top-down from a known result to its operands, so a
conjunct can bound its sibling and a guard can be retired by a predicate that
sits beside it. That second pass is the next thing the range analysis grows.

**Outside Spark: ClickHouse (`src/Functions`, `src/Interpreters/JIT`).** The
calendar was read for milestone 6's lookup-table item; the evaluator was
surveyed on 16 September 2026 (`m10/SCOPE.md`, item 23). It is the one
engine in the survey that both interprets over columns and compiles: functions
declare their contract as flags, a generic layer strips nulls, constants and
dictionaries before the kernel, columns carry sixty-four bytes of padding so no
kernel needs a tail, three-valued logic is `min` and `max` on a two-bit code,
and an LLVM JIT fuses chains of arithmetic, comparison, conversion and logic
into one loop once an expression has been seen three times. Its short-circuit
evaluation runs an `if` arm or an `and` operand only on the undecided rows, and
only when the arm's function says it can throw or is heavy, which is the rule
this engine should adopt for blending against narrowing. Its compiled loop is
scalar IR left to LLVM, Gandiva's bet with Gandiva's compiler; the emitter that
writes lanes is the step it did not take.

**Outside Spark, but for Spark: Comet (`spark/src/main/scala/org/apache/comet`,
`native/spark-expr`).** Surveyed on 16 September 2026 (`m10/SCOPE.md`,
item 24). The one system with this engine's exact contract: a plug-in over
Spark's physical plan that runs what it can elsewhere, falls back for the rest,
and must answer what Spark answers under `ANSI`. It arrived at the same
planning surface - a support level per expression, fallback reasons in
`EXPLAIN`, a support table generated from the code - and it shows the price of
the other `ANSI` choice: raising Spark's errors natively took a query-context
pipeline from the plan to the kernel and back, and the compatibility guide
still lists the ways the errors differ. Its most useful piece is the batch
kernel it compiles from Spark's own generated code to evaluate one inexact
expression inside the columnar pipeline, which is the per-node fallback this
engine has planned and not built. Its kernels are DataFusion's; the emitter
that writes lanes is, again, the step not taken.

**In the literature.** Kersten, Leis, Kemper, Neumann, Pavlo and Boncz (PVLDB
2018) built both designs in one system and measured the difference this engine
rests on: fused loops ran TPC-H Q1 in 68 instructions per tuple against 162 for
vectorised primitives, because intermediates stay in registers, and they note
that fusing adjacent vectorised primitives into one JIT-compiled loop had not
been integrated into any system. The same paper marks where the argument stops:
hash probing favours simple loops that keep more loads in flight, gather buys a
tenth, and SIMD adds little once memory dominates, which this engine's own
boundary measurements confirm and which is why grouping and joins are planned
as separate loops behind a batch boundary. Lang, Passing, Kipf, Boncz, Neumann
and Kemper (VLDB Journal 2020) measured what idle lanes cost inside a fused
pipeline and found materialising survivors at an operator boundary the best
remedy on out-of-order cores, which is the compaction this engine does at its
filter node. The reading notes are `m10/SCOPE.md` item 25, and the
open-access papers are in `sql/varka/papers`.

What this engine does that neither Spark attempt did: it emits the loop as bytecode with the
Class-File API rather than as Java source through Janino, so every projection
is its own class and its call sites stay monomorphic; it fuses the whole
projection with common subtrees computed once across outputs; it carries SQL's
three-valued null logic in mask algebra so `CASE WHEN` runs without branches;
it reads Arrow buffers as `MemorySegment`s with no per-row object on the fast
path; and any failure degrades to the row engine per batch, so declining is a
normal outcome. The measurements that separate the lane from the loop shape,
and the losses printed beside the wins, are the other difference, and they are
what the READMEs of the earlier attempts did not have to offer.
