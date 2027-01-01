# VARKA-851: The plan says which column forms it takes, and at what price

*Planned on 28 December 2026. The plan stands alone: a builder needs this file, 3.1 to 3.3 and 3.6
of `VARKA-850.md`, 3.5 of `VARKA-843.md` (the cost of a kernel) and the repository's `AGENTS.md`
files. Row Y of `PLAN.md`; the design is that plan's 3.6, "What milestone 12 gets". Code was read at
`f455fddc143`, milestone 12's plan at `f38e99fca2d`. Nothing was compiled or run. Changed on
1 January 2027: row 850 reads each form by nodes of its own now, so the record has a price for each
form.*

One part. A scan knows what a file holds; the compiler knows what each form costs its kernel. This
row puts the second into the plan, so that a scan can take the cheapest form for each row group.
The scan that does is milestone 12's row 858; here a scan of the tests stands in for it.

**On a no** the row is withdrawn: the costs come from the graph's extraction. **Worth keeping then**
is 3.2 alone, the trait, with "by value" for predicates and keys and "plain" for the rest, which is
milestone 12's fixed rule. Row 858 would build it.

## 1. Where this came from

`PLAN.md` 3.6 and goal G7; milestone 12's plan, 2.5, "two decisions, at two times".

## 2. The admission check, done

1. **What the scan must decide with**: rows `r` and distinct values `n` of a row group, which it
   reads from the file, and the kernel's costs. By row, a column costs what the kernel costs. In a
   form with entries it costs `main` a row and the part a distinct value (`VARKA-850.md` 3.2): `r *
   main + n * part`. A base plus offsets costs a price a row and no part. *Until 1 January 2027 two
   ways were enough, plain and by value, because one loop decoded every form.* Now a map, an
   unpacking in the loop, a broadcast and an added base differ in what a row costs. So the record
   has one price a row for each form, to be compared with each other and with what the scan itself
   pays to make the form.
2. **The driver can work the numbers out.** `VarkaSizeAdmission` runs the graph on the driver, and
   `VarkaKernelCost` gives picoseconds a row. An executor with wider vectors may price otherwise.
   The forms are a hint about speed; answers do not depend on them.
3. **Where a node meets its scan.** `VarkaColumnarRule` puts a Varka node on a columnar child and
   asks the child for its `vectorTypes`. A child that can give forms is asked there.
4. **Who reads the scan's batches.** If another operator shares the scan's output (a reused exchange
   or a cached plan), it did not agree to a form. A Varka node sits directly on its scan, and the
   scan node with accepted forms is another plan than the one without, so `ReuseExchange` does not
   take one for the other. The accepted forms must therefore be a constructor argument of the node.
5. **Forwarded columns**: a Varka node may pass a column through. 850a decodes it, at a price: it
   counts as a use of the plain column.

## 3. The design

### 3.1 What the plan carries

```java
/** What one input column of a kernel costs, in picoseconds. */
public record VarkaAcceptedForm(int column, long[] perRow, long perDistinct) {
  /** perRow has one entry a Form of row 850, in its order: the kernel's cost a row with this column
      in that form, -1 for a form that no part has built. n: distinct values, or runs, or 1. */
  public long cost(Form form, long r, long n);
  /** The cheapest of the forms offered; PLAIN among equals. */
  public Form cheapest(Set<Form> offered, long r, long n);
  /** A fixed rule for a reader with no costs: PLAIN 1 a row, DICTIONARY, ONE_VALUE 0, else -1. */
  public static VarkaAcceptedForm byValue(int column);
}
```

In `varka`, and `Form` moves there from `VarkaFormVector`, which keeps the name by an import.
`column` is the ordinal in the child's output. The entry of `PLAIN` is the whole kernel's cost
today; the others that of `main` when this column alone comes in that form, by `VarkaKernelCost`
with the prices of 850g; `perDistinct` that of its part, one for all forms with entries, since the
part does not know the form. A column that no class of the kernel is encoded by (`VARKA-850.md` 3.2)
has no part and `perDistinct` 0. **Plain is always accepted.** All forms of `VarkaFormVector` are
accepted wherever this record is given. It is given for a column that the kernel reads as it is and
whose type is one of `VarkaLaneArrow.of`, 2-byte and 16-byte ones included: these are the columns
that 850a decodes. A derived input (a string that gives a weekday or a truncation level) has no
record, nor has a column that no kernel reads; both get plain values.

`VarkaAcceptedForms.of(CompiledVarkaProjection fused, VarkaEmitOptions options)` makes the list, one
`VarkaValueSplit.of` a column and form, at planning. More than 8 input columns: the first 8 by
ordinal, so planning cannot grow without end; EXPLAIN says so.

*Two columns by value* at once save the sum of what each saves, or a little less. The scan may add.

### 3.2 How a scan hears of it

```scala
/** A columnar node that can give a column in a form of [[VarkaFormVector]]. */
trait VarkaFormSource extends SparkPlan {
  /** This node, allowed to give the listed columns in any form; the others stay plain. */
  def withAcceptedForms(forms: Seq[VarkaAcceptedForm]): SparkPlan
}
```

The new node's `vectorTypes` names `VarkaFormVector` for the listed columns and `ArrowColumnVector`
for the rest, and every batch keeps to it: a row group that stays plain comes as `Form.PLAIN`
(`VARKA-850.md` 3.1). Spark casts to the declared class in generated code, so a mix would fail.

In `sql/core`, `org.apache.spark.sql.execution`. `VarkaColumnarRule`, where it builds a Varka node
over `child`: if the child is a `VarkaFormSource`, the node gets `child.withAcceptedForms(...)`.
Through nothing else: a filter between them reads values, and is itself the node that agrees.
Until a node is asked, it gives plain `ArrowColumnVector`s. That is "a form is agreed".

### 3.3 What a user sees

`EXPLAIN FORMATTED` of a Varka node over such a source gets one line:

    Column forms: d by codes from 40% distinct down (plain 310 ps, codes 95 ps + 540 ps a value)

The share is the largest `n / r` at which codes win; "never" if none. The other forms are in the
extended text. `docs/sql-varka.md` gets a
paragraph under "Telemetry and debuggability".

### 3.4 What is deliberately unchanged

Kernels, and plans without a `VarkaFormSource`, which today are all of them.

## 4. Files

| file | what |
|---|---|
| `VarkaAcceptedForm.java`, `VarkaAcceptedForms.java` (new, `varka`) | 3.1 |
| `VarkaFormSource.scala` (new), `VarkaColumnarRule.scala` (`sql/core`) | 3.2 |
| `VarkaProjectExec.scala`, `VarkaFilterExec`, their formatted text | 3.3 |
| `VarkaFormTestScanExec.scala` (test, of 850c) | implements the trait |
| `VarkaAcceptedFormsSuite.java`, `VarkaFormSourceSuite.scala` (tests, new) | |

Hand-kept lists: none. The golden files of plans do not change, since no source has the trait.

## 5. Tests, and what each is for

- **"the numbers are the kernels'"** (`VarkaAcceptedFormsSuite`): for `month(d) = 3`, `d * 2 + x`
  and a kernel without a part, the numbers of each built form are `VarkaKernelCost`'s of the kernels
  that 850c runs, worked out apart in the test. At the `n / r` where `cheapest` turns from codes to
  plain, both sides are equal within one row's cost. A form that is not built has -1 and is never
  the cheapest. Over K3 it prints how many columns gain by value; over 0.
- **"the scan is asked, and only for what is read"** (`VarkaFormSourceSuite`): over the test scan a
  Varka projection and a filter each hand over the forms of their columns; a `SMALLINT` and a
  `DECIMAL(15, 2)` have one; a string column has none, also where the kernel derives `next_day`'s
  weekday from it. Under Spark's own `ProjectExec` the scan is not asked and gives plain vectors:
  the test looks at the class of each vector.
- **"the cheapest is taken, and right"**: the test scan has row groups with 10 distinct values and
  with all distinct (as `Form.PLAIN`) and follows `cheapest`; the answers are Spark's and
  `numByValueBatches` is over 0 and under the number of batches. With the sign of the comparison
  turned round in the test scan the count changes: the test asserts both counts.
- **"no reuse across an agreement"**: a union of one scan under Varka and under Spark: the two scan
  nodes are not the same plan, and the answers are right.
- **"EXPLAIN says it"**: the line of 3.3 for a gain, for "never", and none over a plain cache.

## 6. The measurement

Is the price's turning point the real one? `VarkaColumnFormBenchmark` (850c) has the times by
number of distinct values. For its three kernels the share at which the measured lines cross is set
beside the one of 3.3. **The rule**: if for a kernel they are over a factor of 2 apart, section 9
says which price is off and row 842's table is measured again for it; the form of the record stays.
Planning time: `VarkaCompileBenchmark` as in `VARKA-847.md` 6, unchanged without a source.

### 6.1 Predictions, registered before the run

1. `month(d) = 3` wins by value down from 30% to 70% distinct; `d * 2 + x` never. (Not a year: see
   `VARKA-850.md` 3.2. The month costs the same split, so the range is as it was.)
2. The crossing by price and by time lie within a factor of 1.5 for two of three kernels.

## 7. Risks

1. **Milestone 12 wants another shape.** Its row 858 is the only user. The lead reads its 2.5, 2.2
   and that row again before this row is handed out. The record is a column and a few numbers, and
   is easy to change until 858 is built.
2. **The scan's own costs** are not in here: what it pays to unpack or decode is its to measure.

## 8. Sequencing

| part | what | counted lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 851 | accepted forms and costs in the plan | about 650 | 850c | 850d, 850e, 850h |

The parts d, e and h each fill their own entries of `perRow`, if they merge after this row: a line
in the prices and a case of the first test.

**Together with milestone 12's plan**: 850 and 851 define the vector class, the forms, the kernels
and this record. Row 858 makes the vectors and chooses, over the pages of rows
855 and 856. When this row is done, its lead tells the one
of milestone 12 to put `VarkaFormSource` where its plan says "the plan carries".

### 8.1 The build sheet

- **Title:** `[VARKA-851] Tell a scan which column forms a kernel takes, and their cost`
- **Branch:** `varka-851-accepted-forms`, from master after 850c merged. **Builder:** Sonnet-class.
- **Size:** records 160, trait and rule 60, text and docs 60, suites 320, plan and row 50.

**B0.** Structure (any other answer: stop and report):

1. `git grep -n 'record VarkaValueSplit' -- sql/catalyst/src/main` and `git grep -n
   'VarkaFormTestScanExec' -- sql/core/src/test` print 850's classes.
2. `git grep -n 'mkVarka\|VarkaProjectExec(' -- '*VarkaColumnarRule.scala'` lists where a node is
   put on its child. Each gets the same call.

Steps: the records and their suite; the trait and the rule; the test scan's choice; the text; the
comparison of section 6; section 9.

## 9. Outcome

Not started.
