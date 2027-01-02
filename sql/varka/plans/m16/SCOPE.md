# Milestone 16: code of one row, in place of Janino

*Scope, 2 January 2027. The second of the two milestones that the owner chose for Varka's fallbacks
to code that Janino compiles. Milestone 15 adds scalar loops inside the kernels. This one replaces
the generated code that handles one `InternalRow` at a time. It starts after milestone 15, which
follows milestone 14, whose plan comes in a pull request of its own. No row of it has a number yet.*

## 1. The question

The owner's long-term goal is that Varka replaces Catalyst's code generator. Its date is open, and
this milestone is a part of the way, not the end of it. What is left for that, after the kernels,
is the code that reads one row and writes one row. Can Varka emit it with the Class-File API, with
the same answers and the same errors as Spark?

## 2. Where Janino's code runs for Varka today

Eleven places in Varka's own operators compile a projection or a predicate. Five evaluate
expressions, one evaluates and copies, and five only copy rows. Outside Varka's operators it is
Spark's whole-stage code: 452 of the 650 functions in Varka's census are outside its scope (152 of
them over strings, 88 aggregates, 69 over nested types), and so are joins, sorts and aggregation.

Seven of Spark's generators stand outside whole-stage code (`m10/SCOPE.md`, section 1): those of
`UnsafeProjection`, `MutableProjection`, `SafeProjection`, predicates, orderings, the joiner of two
rows and the column accessor. Varka's eleven places use the first two and the predicates.

## 3. In steps, each useful alone

1. **The copies** in Varka's operators, where the block writer of row 871 does not reach. No
   expression is evaluated, so this is the smallest step and a test of reading and writing rows.
2. **The entries beside a kernel** that milestone 15 leaves over, for the types Varka knows.
3. **The whole projection or condition of a batch that fell back**, for the same types.
4. **Strings, binary and nested types**, as far as milestones 10 and 14 have brought them by then.
5. **Whole stages**: joins, aggregation and sorts. Only an outline belongs here. Milestone 10's
   grouping comes first, and so does a plan for joins, which no milestone has yet. This step may
   become a milestone of its own. The other four generators, and Spark's own uses of the three that
   Varka calls, belong to it. Steps 1 to 4 retire none of the seven.

## 4. What is hard

- **Errors.** Here Spark is no longer behind us. Each error has to be Spark's: its class, its
  parameters, its place in the query, and the order in which the expressions raise.
- **The independent check.** Today Spark's row path is what catches a wrong kernel. If Varka writes
  that path too, the check is gone. So Spark's own code stays in the tests and behind a switch.
- **The gain is not shown.** New classes start cold in the JVM, as Janino's do; what is saved for
  certain is only the time Janino takes to compile. No measurement says how much that is.
- **Size**: 64 KB for a method, and 8,000 bytes for one that C2 compiles. Varka already splits.

## 5. Before its first row

1. **Measure Janino's share** of a query's time, cold and warm, on TPC-DS: compiling, and running
   the code it made. If both are small, steps 1 to 3 are worth doing for independence alone, and the
   owner decides whether that is enough.
2. **Write the list of Spark's errors** that the types of step 2 can raise, from Spark's tests.
3. **Try one projection of three entries** by hand in the test tree, against Janino's: time to the
   first row, and time a row when warm.

## 6. Done when

1. With the switch on, no Varka operator compiles with Janino for an expression or a copy whose
   types Varka knows, after step 3. After step 4 the same holds for the types that step brought.
2. Spark's own expression suites give the same answers and the same errors with it.
3. No query of TPC-DS over cached tables is slower than with the switch off, in a pair of runs on
   one CPU model, each query cold and then warm; and `VarkaColdPathBenchmark`, with the new path as
   an arm, is not slower on its first run. The never-slower gate has no queries and no cold timing.
4. Steps 4 and 5 each have a plan, or a written reason to stop.
