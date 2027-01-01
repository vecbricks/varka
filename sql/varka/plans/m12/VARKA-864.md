# VARKA-864: The distribution

Code was read at `c3c43cdb081`; every `file:line` is of that commit. The ASF's pages were read on
28 December 2026. This plan is no legal advice; what it says about licences and names is checked by
the owner before anything is published.

## 1. Where this came from

Milestone row L (`PLAN.md` 2.9, goal G6): a user downloads one archive or one image, starts it in
place of Spark's server, and Varka runs. Today no download can: the engine's jar is in test scope,
so a packaged Spark has none (`sql/varka/ISSUES.md`, "12. The engine jar is not in the
distribution"). Items 53 and 54 of `m10/SCOPE.md` add the inventory of a plugin and a support table
for users.

**Not decided here**, by the owner's word: on which Spark the download is built, when it appears,
and where. This row makes everything up to the files. **Publishing is the owner's step** (8.5).

## 2. The admission check, done

1. **Without the engine's jar Varka does not run, and no query fails.** Every emitted kernel is
   linked against `VarkaVectorSupport` (`VarkaDescriptors.java:78`, in catalyst). Without it each
   batch goes to the row engine; the plan still says `VarkaProjectExec`. So a check must read
   metrics and not the plan, and taking the jar away is the fault to plant.
2. **The engine needs nothing new.** Its dependencies are `arrow-vector` and `arrow-memory-netty`
   19.0.0 (`sql/varka/engine/pom.xml:66-77`), which Spark ships. It is pure Java. The native parts
   in the download are Spark's own: snappy-java, zstd-jni, lz4-java, Netty.
3. **The Java options are there.** `JavaModuleOptions.java:30` has `--add-modules=
   jdk.incubator.vector` in Spark itself, and the fork adds one `--add-exports`. `bin/spark-submit`
   and the executors' commands use them.
4. **What a machine without the parts gets:**

   | the machine has | what happens |
   | :--- | :--- |
   | Java older than 25 | Spark does not start: its classes are of release 25 |
   | Java 25 or newer without the module | Java does not start: "Module ... not found" |
   | an own JVM that embeds Spark without the option | Spark runs, Varka falls back |
   | x86 with vectors of 128 bits | Varka runs; what compares 64-bit values is left to Spark |

   So the download needs Java 25 or newer with that module, and says so first.
5. **Two settings are off by default**: `spark.sql.codegen.varka.enabled` (`SQLConf.scala:3829`) and
   the cache in Arrow's form, `spark.sql.cache.serializer` (`StaticSQLConf.scala:234`), which Varka
   needs to read a cached table. The Arrow cache takes every type but those `ArrowUtils` refuses,
   user-defined ones and intervals among the accepted.
6. **How Spark makes its download.** `dev/make-distribution.sh` runs `mvn clean package`, copies
   `assembly/target/scala*/jars`, the examples, `LICENSE-binary`, `licenses-binary`,
   `NOTICE-binary`, `conf/*.template`, `bin`, `sbin`, `python`, and the Dockerfiles if Kubernetes
   was built. Without `--tgz` it leaves all in `dist/`. Its archive is named
   `spark-<version>-bin-<name>` (`:332`).
7. **The image.** Spark's Dockerfile starts from `eclipse-temurin:25-jre`, copies neither `conf` nor
   the licence, and is labelled as the Apache Spark project's. **Not verified**: that this Java
   has the module. It is the first step of 864c.
8. **The ASF's rules.**
   - A changed version "must" have a new name (https://www.apache.org/foundation/marks/faq/). The
     form "powered by Apache Spark" is allowed; "Spark" in a product's name is not
     (https://spark.apache.org/trademarks.html), and no logo.
   - A changed build may be called Apache Spark only if its changes were accepted there
     (https://www.apache.org/foundation/marks/downstream.html). Ours were not.
   - Licence, section 4: pass on the licence and the NOTICE, and mark the files that were changed.
     How to mark them was question 11: one comment line in each, before anything is published.
   - Only the PMC's vote makes an ASF release. Ours is none, and must not read like one.
   - `org.apache.spark*` in Maven Central is the ASF's. So jars go into the archive and nowhere
     else.
   - **Notices of others in our code.** All files that the fork added under `src/main` were
     searched. The engine's jar has nine classes and none with a notice of its own. Three classes of
     the catalyst jar have one: `IntelSinCosTables` and `VarkaMathIntelSinCos` (Intel, BSD of three
     clauses), which `LICENSE-binary:466-468` and `licenses-binary/LICENSE-intel-libm.txt` cover;
     and `VarkaMathPort` (Sun's fdlibm, "provided that this notice is preserved"), which **nothing
     covers**. Its own header is wrong too: it gives `e_log.c`, `e_log10.c` and `s_log1p.c` the
     notice of 2004, and they have the one of 1993; and it leaves out `e_asin.c`, `e_acos.c`,
     `s_atan.c`, `e_atan2.c` and `e_hypot.c`, all of 1993. Compared with fdlibm 5.3's files, as
     `vecbricks/vfdlibm` keeps them. The calendar's algorithms, by Hinnant and by Neri and
     Schneider, are written from their descriptions and carry no notice.
   - `NOTICE-binary` says that "this Apache Software Foundation distribution" may be exported under
     an exception. That sentence is about theirs, and the owner has to see to ours.
9. **The inventory of a plugin** (item 53): what a jar beside an unchanged Spark could carry.
   Against the point where the fork left upstream (`b9790887656b`), 55 of Spark's files are changed.

   | part | in a jar? |
   | :--- | :--- |
   | the rule that places Varka's nodes | yes, by `injectColumnar`; it must run last |
   | the nodes, the compiler, the engine | yes |
   | the Arrow cache | yes, by `spark.sql.cache.serializer` |
   | the settings | yes, registered from a class in Spark's package |
   | this milestone's reader | only as nodes in place of Spark's scan; 854 changes that scan |
   | `Columnar.scala`, `InMemoryTableScanExec`, columnar writes in v2, `FilterExec`'s helpers | no |
   | `--add-exports` for the CPU's features | by the user, in `extraJavaOptions` |

   It compiles against Spark's inner classes, so it needs a jar for each Spark version, and Java 25
   where Spark 4.3 allows 17. **Conclusion**: possible for expressions over cached data, dearer for
   the reader. Nothing is built; the owner has this table when the question comes back.

**What needs a run**: point 7, and the examples (3.4).

## 3. The design

### 3.1 The engine as a runtime dependency (864a)

- `sql/core/pom.xml:301-306`: scope `runtime`, with `<exclusions>` of `*:*`, since Spark names its
  Arrow itself. `sql/catalyst/pom.xml` stays at `test`. No main code may compile against the engine,
  and `runtime` keeps it so.
- sbt drops a dependency on a module of the same build. `CopyDependencies`
  (`project/SparkBuild.scala:1938`) also copies `(LocalProject("engine") / Compile / packageBin)
  .value`, for `assembly` alone. sbt's file name has a Scala suffix and Maven's has none: the target
  is `varka-engine.jar` in the sbt tree, and an older `varka-engine*` there is deleted.
- `dev/deps/spark-deps-hadoop-3-hive-2.3` gets one line, `varka-engine/0.1.0-SNAPSHOT//
  varka-engine-0.1.0-SNAPSHOT.jar`, written by `dev/test-dependencies.sh --replace-manifest` in CI's
  output and not by hand.
- `dev/varka_bench_surface.sh:136-154,341` no longer passes `--driver-class-path`, and `engine_jar`
  (`:300`) goes. `dev/varka_surface_build.sh` keeps building the jar, since
  `varka-surface-benchmark.yml:215,331` keeps it in its cache; only its comment changes.
- Texts that say "test scope" or "`--jars`" are put right: `docs/sql-varka.md` ("Deployment and
  requirements" and "Neither node is `CodegenSupport`"), `ISSUES.md` 12 (closed),
  `VarkaColumnarToRowExec.scala:86-89`, `VarkaGeneratedClassLoader.java:38`, `pom.xml:97`,
  `sql/varka/engine/pom.xml:26`, `project/SparkBuild.scala:1536,1578`.

### 3.2 The archive (864b)

`dev/varka_make_distribution.sh --version <v> --spark-base <commit> [--keep-dir]`:

1. runs `dev/make-distribution.sh -Phadoop-3 -Pyarn -Pkubernetes -Phive -Phive-thriftserver`, which
   is not changed;
2. in `dist/`: `RELEASE` becomes "Varka <v>, powered by Apache Spark. Built from commit <c> of
   https://github.com/vecbricks/varka, which is based on commit <base> of Apache Spark. This is not
   a release of the Apache Software Foundation."; `README.md` is replaced by
   `sql/varka/dist/README.md`; `conf/spark-defaults.conf` is `sql/varka/dist/spark-defaults.conf`;
   `NOTICE` gets `sql/varka/dist/NOTICE-varka` at its end; `docs/sql-varka-functions.md` is copied
   if it is there;
3. writes `MODIFICATIONS`: two sentences and `git diff --name-status <base> HEAD`. The licence asks
   for more, a line in each changed file (question 11, the owner's yes of 1 January 2027): that is a
   small pull request of its own (8.5). It changes no step here, and only publishing waits for it;
4. copies the check (3.3) to `bin/`; fails if `jars/` has no or two `varka-engine*`, or if one of
   these is missing: `LICENSE`, `NOTICE` with the text of `NOTICE-varka` at its end,
   `MODIFICATIONS`, `RELEASE`, `licenses/LICENSE-fdlibm.txt`, `licenses/LICENSE-intel-libm.txt`. And
   it fails for a **notice that nobody listed**: each file under a `src/main` that the fork added
   and that matches `Copyright \([cC]\) [0-9]{4}` must be named in `LICENSE`;
5. packs `varka-<v>-bin-hadoop3.tgz` with a `.sha512`. The folder in it has the same name.

`spark-defaults.conf`, by the owner's answer (a) to question 8:

    spark.sql.codegen.varka.enabled true
    spark.sql.cache.serializer org.apache.spark.sql.execution.columnar.ArrowCachedBatchSerializer

Varka's internal switches, `spark.sql.codegen.varka.parquet.filterFirst.enabled` and
`...parquet.forms.enabled` among them, are not named there and keep their defaults: rows 857 and 858
decide those.

**The licence files**, in the tree, so that every build has them:

- `licenses/LICENSE-fdlibm.txt` and the same in `licenses-binary/`, new, with this text:

      The fdlibm 5.3 files e_exp.c, e_pow.c and s_expm1.c:

      Copyright (C) 2004 by Sun Microsystems, Inc. All rights reserved.

      Permission to use, copy, modify, and distribute this
      software is freely granted, provided that this notice
      is preserved.

      The fdlibm 5.3 files e_acos.c, e_asin.c, e_atan2.c, e_cosh.c, e_hypot.c, e_log.c, e_log10.c,
      e_sinh.c, s_atan.c, s_log1p.c and s_tanh.c:

      Copyright (C) 1993 by Sun Microsystems, Inc. All rights reserved.

      Developed at SunSoft, a Sun Microsystems, Inc. business.
      Permission to use, copy, modify, and distribute this
      software is freely granted, provided that this notice
      is preserved.

- `LICENSE` and `LICENSE-binary` get a heading "fdlibm (Sun Microsystems)" after the list of BSD
  3-Clause, with the full path of `VarkaMathPort.java` under it.
- `VarkaMathPort.java`'s header names the files of each notice as above. Only the comment changes.
- `sql/varka/dist/NOTICE-varka`, which is appended to `NOTICE`:

      Varka

      This is Varka, a modified version of Apache Spark, made by the contributors of
      https://github.com/vecbricks/varka. It is not a release of the Apache Software Foundation and
      is not endorsed by it. The file MODIFICATIONS lists the files that were changed or added.

      Varka's mathematical functions are derived from fdlibm, Copyright (C) 1993 and 2004 by Sun
      Microsystems, Inc., and from Intel's libm, Copyright (c) 2014, Intel Corporation. Their terms
      are in licenses/LICENSE-fdlibm.txt and licenses/LICENSE-intel-libm.txt.

`README.md`, one page: what it is and is not; Java 25 or newer with the module, and how to look; how
to start; how to see that Varka runs (`bin/varka-check`, and `numVarkaBatches` in the UI); how to
switch it off; that an own `SPARK_CONF_DIR` or `spark-defaults.conf` must take over the two lines;
that on Kubernetes the machine that submits decides the settings; that it was checked on x86 alone.

Names inside are left: `bin/spark-submit`, the packages, `spark.version`, the shell's greeting and
the UI with Spark's logo. About the last two the owner asks the ASF's trademark address before
publishing (question 9, answered (a) on 1 January 2027).

### 3.3 The check that Varka runs (864b)

`dev/varka_dist_check.sh <home>`, also in the archive as `bin/varka-check`, with the Scala
file beside it as `bin/varka-check.scala`; it needs Java alone.

1. `java -version` is 25 or more and `java --list-modules` names the module, else it says which is
   missing and stops.
2. Starts Spark's own server, as a user would: `sbin/start-master.sh --host localhost` and
   `sbin/start-worker.sh spark://localhost:7077`, both stopped by a `trap`. `SPARK_LOG_DIR`,
   `SPARK_PID_DIR` and `SPARK_WORKER_DIR` lie in a new folder, since the container's user cannot
   write to Spark's. Then `bin/spark-shell --master spark://localhost:7077 -i <the Scala file> <
   /dev/null` in that folder. The executor is a process of its own, so its class path and Java
   options are tested too. **No setting is passed**: the archive's own are under test.
3. The script caches 100,000 rows with `DATE`, `INT`, `BIGINT` and `DECIMAL(12,2)` columns and
   nulls. **Must run in Varka on every machine**: the projection `date_add(d, 7), i + 1` and a
   filter on `i`, whose lanes have 32 bits. **May be left to Spark**: a filter on the `BIGINT` and
   one on the `DECIMAL` column, since x86 with 128-bit vectors has no masks for 64-bit lanes
   (`VarkaKernelPlan.twoLaneMasksFallBack`). If the plan of one of these two has no Varka node, the
   script prints "left to Spark on this machine: <query>" and checks its rows alone; with a node,
   all of step 4 holds for it. Expected rows come from the same queries with
   `spark.sql.codegen.varka.enabled=false`, whose plans must have no Varka node.
4. A new kernel serves nothing until it is compiled, so each query with a Varka node is repeated
   until a run has `numVarkaBatches` over 0 and every `numFallbackBatches*`, `numWarmupBatches` and
   `numEmissionFailures` at 0, for 120 seconds at most. The metrics are read from the executed
   plan's Varka node, through `AdaptiveSparkPlanExec.executedPlan` if there is one. Rows are
   compared in every run.
5. The last line is `VARKA RUNS`, if both queries of the first kind did, or `VARKA DOES NOT RUN:
   <what>`. The shell script asks for the
   first and exits with 1 otherwise, since a failed script leaves `spark-shell` at 0.

**Planted faults**, `--self-test <home>`: without the engine's jar, and without
`conf/spark-defaults.conf`, the check must fail, each with its own message; the parts are put back
by a `trap`. *Fails if the check only reads plans.*

### 3.4 Spark's bundled examples (864b)

There are 486 with a `main`: 205 Scala, 134 Java, 147 Python. Many need a server, a database or
arguments, and a list of those kept by hand would hide failures. So **each is run twice**, with the
archive's settings and with both of Spark's defaults, and the rule is: *an example that ends with 0
under Spark's settings does so under ours.*

`dev/varka_dist_examples.sh <home> <scala|java|python> <on|off> <out.tsv>` runs each from the
archive's root with no arguments, `timeout 120`, and afterwards deletes what was not in the root
before. A failure is tried once more. `--compare on.tsv off.tsv` applies the rule and prints both
counts. It also fails under a floor of passes with "off": 90% of the first run's count, written into
the script, so that a broken run is not taken for "all need a server".

### 3.5 The workflow (864b)

`.github/workflows/varka-distribution.yml`: on `workflow_dispatch` with a version, and on a push
that changes the files of this row, so that a branch tests it before it is on `master`. Jobs:
*build* (full history, `git fetch` of upstream for the merge base, the archive as an artifact);
*check*, on a new runner with nothing but `setup-java` 25 and the artifact: the check, then
`--self-test`; *examples*, six jobs and the comparison. `permissions: contents: read`, and **no step
publishes**.

### 3.6 The image (864c)

`bin/docker-image-tool.sh` of the unpacked archive builds Spark's image. On it,
`sql/varka/dist/Dockerfile`:

    ARG base
    FROM ${base}
    USER root
    COPY conf/spark-defaults.conf /opt/spark/conf/
    COPY LICENSE NOTICE MODIFICATIONS README.md RELEASE /opt/spark/
    COPY licenses /opt/spark/licenses
    ARG version
    ARG revision
    LABEL org.opencontainers.image.title="Varka" \
      org.opencontainers.image.description="Varka, powered by Apache Spark. Not an ASF release." \
      org.opencontainers.image.authors="The Varka contributors" \
      org.opencontainers.image.vendor="vecbricks" \
      org.opencontainers.image.url="https://github.com/vecbricks/varka" \
      org.opencontainers.image.source="https://github.com/vecbricks/varka" \
      org.opencontainers.image.ref.name="Varka Scala/Java Image" \
      org.opencontainers.image.licenses="Apache-2.0" \
      org.opencontainers.image.version="${version}" \
      org.opencontainers.image.revision="${revision}"
    USER 185

The base has `authors`, `ref.name`, `licenses` and an empty `version` (`Dockerfile:21-25`); a label
set again replaces the inherited one, so none of the ASF's is left. So Spark's file stays unchanged
and is followed. Name: `varka:<v>`. Java and Scala alone; a Python image is not made. The workflow
builds it on x86, runs the check with `docker run -e HOME=/tmp varka:<v> /opt/spark/bin/varka-check
/opt/spark`, which the entry point passes through (`entrypoint.sh`, "pass-through mode"), and runs
`SparkPi`. On Kubernetes the driver's settings come from the submitting side, so an image alone does
not switch Varka on for a job sent by a stock Spark; the README says it.

### 3.7 The support table for users (864d)

`dev/varka_support_table.py` writes `docs/sql-varka-functions.md`, one line for each of Spark's 637
functions and operators in `census.tsv`, and 814's aggregates: name; the types it runs for in Varka;
the types it does not, and why. It imports `read`, `left_reason` and `owner_declined` from
`dev/varka_census.py`. Row numbers mean nothing to a user, so a table in the script turns each
reason of the census into a sentence: "owed to row ..." is "not yet", "fused in part" is "for some
forms", an entry out of scope has its own ("takes or returns a string"). **A reason that the table
lacks is an error.** Types get their SQL names from `sql/varka/types.tsv`. The casts are a link to
the generated block of `docs/sql-varka.md`, and what of a Parquet file is read is a link to 854's
section there. `--check` fails when the page is stale, beside `varka_census.py --check`
(`build_and_test.yml:2072`).

### 3.8 What is deliberately unchanged

`dev/make-distribution.sh`, Spark's Dockerfiles, `bin/`, the defaults in `SQLConf`. No plugin is
built. No pip package, nothing in Maven Central, no Arm image. No op counts: no kernel changes.

## 4. Files

| file | part |
|---|---|
| `sql/core/pom.xml`, `project/SparkBuild.scala`, `dev/deps/spark-deps-hadoop-3-hive-2.3` | a |
| the scripts and texts of 3.1 | a |
| `dev/varka_make_distribution.sh`, `dev/varka_dist_examples.sh` (new) | b |
| `dev/varka_dist_check.sh`, `dev/varka_dist_check.scala` (new) | b |
| `sql/varka/dist/`: `README.md`, `spark-defaults.conf`, `NOTICE-varka` (new) | b |
| `licenses/LICENSE-fdlibm.txt`, `licenses-binary/LICENSE-fdlibm.txt` (new) | b |
| `LICENSE`, `LICENSE-binary`, `VarkaMathPort.java`'s header (changed) | b |
| `.github/workflows/varka-distribution.yml` (new; one job more in c) | b, c |
| `sql/varka/dist/Dockerfile` (new) | c |
| `dev/varka_support_table.py`, `docs/sql-varka-functions.md` (new) | d |

Hand-kept lists: a bullet in `sql/varka/.agents/tools.md` for each new `dev/varka_*`
(`dev/varka_tools_lint.py` asks for it); `sql/varka/MAP.md`; licence headers, `#` comments in the
configuration and the Dockerfile, and a `dev/.rat-excludes` entry for `NOTICE-varka`.

## 5. Tests, and what each is for

1. (a) `assembly` has no tests of its own, so one step after CI's `assembly/package`
   (`build_and_test.yml:847`): exactly one `varka-engine*` in `assembly/target/scala*/jars`. *Fails
   without the row.*
2. (a) `dev/test-dependencies.sh` in CI: the manifest is the Maven side of the same.
3. (a) The surface benchmark still fuses without `--driver-class-path`: on the pushed branch, `gh
   workflow run varka-surface-benchmark.yml --ref varka-864a-engine-runtime -f stop-after=run -f
   require-datapath=any -f only=date_add`. Its Varka arm has `--expect-fused` (`:342`) and fails if
   nothing fuses.
4. (b) The check on the fresh runner, and its two planted faults (3.3). And once more with
   `JDK_JAVA_OPTIONS=-XX:MaxVectorSize=16`, which every `java` of that shell reads: it must say
   `VARKA RUNS`, and that the filters on `BIGINT` and `DECIMAL` are left to Spark. *Fails if the
   check asks 128 bits for what they cannot do.*
5. (b) The examples by the rule of 3.4; `--self-test` of `--compare` over two small tables: one
   that passed off and failed on, one that failed in both, one that is missing, one under the floor.
6. (b) `varka_make_distribution.sh --self-test`, over a made-up `dist/`: each file of step 4 taken
   away in turn makes it fail, the two licence files and the end of `NOTICE` among them; an added
   class with a line "Copyright (C) 2001 by X" that `LICENSE` does not name makes it fail; `RELEASE`
   and the archive's name do not begin with "Spark".
7. (c) The check inside of the container, as user 185; **all** labels of `docker inspect`: the ten
   of 3.6 have exactly their values, and in every other one, and in `title`, `authors`, `vendor` and
   `ref.name`, there is no "apache", in any case. The same test over the base image must fail;
   `/opt/spark/LICENSE`, `NOTICE` and `MODIFICATIONS` exist.
8. (d) Doctests: a function of each kind; an unknown reason fails; every name of the census is on
   the page once; a changed cell makes `--check` fail.

## 6. The measurement

None of speed: the finish line is row 853's. Written into section 9: sizes of the archive and the
image, the minutes of each job, how many examples passed with "off" and "on", and the seconds until
the check saw the first Varka batch.

### 6.1 Predictions, registered before the run

1. The archive grows by under 1 MB against one without the engine.
2. `25-jre` has the module, since Spark's own options would not start without it.
3. The check sees Varka in under 20 seconds after the first query.
4. About three quarters of the examples pass with "off", and all of those with "on".

## 7. Risks

- **Everybody gets a jar that few use.** It is small and does nothing while the switch is off.
- **A Maven job with `-pl` cannot find the engine.** Those of `build_and_test.yml` and
  `maven_test.yml` install it already; `runtime` asks for it where `test` did.
- **An example is random or slow and fails with "on" by chance.** One more try; a second failure is
  looked at and not listed away.
- **A user's own settings hide ours.** Then Spark runs as usual without Varka. The README and
  `bin/varka-check` are the answer.
- **Names and licences.** Read, not decided by a lawyer. The owner looks before publishing.

## 8. Sequencing

| part | what | lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 864a | the engine's jar in every packaged Spark | 130 | none | 864d |
| 864b | archive, licences, check, examples, workflow | 860 | 864a | 864d |
| 864c | the image | 190 | 864b | 864d |
| 864d | the table of functions for users | 390, and the generated page | 814 | a, b, c |

No part waits for the reader. When the owner lets `spark.sql.parquet.impl=varka` into the download,
one line is added to `spark-defaults.conf` and one Parquet query to the check.

### 8.1 Part 864a

**Title:** `[VARKA-864] Ship the engine's jar with every packaged Spark`
**Branch:** `varka-864a-engine-runtime`, from `master`
**Size:** about 130 counted lines.

1. The two builds, the step of test 1, the scripts, the texts.
2. Let CI's dependency job print the manifest's difference; commit that line.

### 8.2 Part 864b

**Title:** `[VARKA-864] Build an archive that runs Varka, and check that it does`
**Branch:** `varka-864b-archive`, from `master` after 864a merged
**Size:** about 860 counted lines: 620 of scripts, 160 of workflow, 80 of licence texts.

1. The licence files, `sql/varka/dist/` and the archive's script with its self-test.
2. The check with its planted faults; the examples; the workflow. Pushing the branch runs it.
3. Set the floor of 3.4 from the first run; numbers into section 9.

### 8.3 Part 864c

**Title:** `[VARKA-864] Build a container image that runs Varka`
**Branch:** `varka-864c-image`, from `master` after 864b merged
**Size:** about 190 counted lines.

1. In the workflow, before the build: `docker run --rm eclipse-temurin:25-jre java --list-modules`.
   If `jdk.incubator.vector` is missing, the tool gets `-b java_image_tag=25-jdk`. Nothing else
   depends on the answer.
2. The Dockerfile, the job, test 7.

### 8.4 Part 864d

**Title:** `[VARKA-864] List for users what runs in Varka, function by function`
**Branch:** `varka-864d-functions`, from `master` after 814 merged
**Size:** about 390 counted lines; the page is generated.

1. The script with test 8; the page; the step in CI; links from `docs/sql-varka.md` and `README.md`.

### 8.5 The owner's steps, not a part

Choose the Spark version and `<v>`; read `NOTICE`, the export text and the name; ask the ASF's
trademark address about the greeting and the logo (question 9); upload the archive, its checksum and
the image; announce it.

**Before that, one pull request that is nobody's part yet**: the line "Modified by the Varka
contributors" in each changed file of Spark, by a script that takes its list from `git diff
--diff-filter=M --name-only <base>`, the files changed and not those added, and prints the files
that cannot hold a comment (question 11, answered (a)). Title: `[VARKA-864] Mark the files of Spark
that Varka changed`. It is built late, right before publishing, since it touches a line in every
file that a merge from upstream touches too.

## 9. Outcome

Not started.
