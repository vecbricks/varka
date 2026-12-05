<!--
Licensed to the Apache Software Foundation (ASF) under one or more
contributor license agreements.  See the NOTICE file distributed with
this work for additional information regarding copyright ownership.
The ASF licenses this file to You under the Apache License, Version 2.0
(the "License"); you may not use this file except in compliance with
the License.  You may obtain a copy of the License at

   http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
-->


# VARKA-721: Classify the emit options as local or global

## 1. Where this came from

Row 721 of `m8/PLAN.md`, filed 5 December 2026, from row 720's admission check. That check was to
establish whether a matrix could be narrowed to the configurations a change reaches; it found the
derivation unsound for the case that motivated the row, and this row is what has to exist first.

## 2. The distinction

An emit option is **local** when it changes only the code that names it, and **global** when it
changes the emitted code of shapes that never name it.

- A **global** option is one the emitter consults for every shape it builds, or one that changes
  the lowering of a class of expressions wherever they appear: the wide conversion form, CSE, the
  lane width and species, the method byte budget, the warmup policy.
- A **local** option is one the emitter reads only for the node kind that selects it: a subject's
  own arm, a family's knob, a rounding variant a node opts into.

The counterexample that forces the distinction: #1898 changed the decimal cast compiler and the
cast table, neither of which mentions `wideConversionForm`; the defect it left showed only under
`useAVX=2,wideConversionForm=MAGIC`, and reached master through a scoped matrix in which that
combination was absent. Any rule of the form "keep the configurations named by the change" reads
that case as "no options referenced", keeps everything, and learns nothing.

## 3. What this row builds

A table, one row per option in `VarkaEmitOption`'s registry, naming the option, its class (local or
global), and the reason - the code that consults it, or the rule that makes it local. A test holds
the table to the registry: every option appears once, an option added without an entry fails, and
the entries that claim locality name where the emitter reads them only for a node kind.

## 4. Why it is worth a row

- Row 720's step 2 cannot be built without it, and row 720's explicit input is the safe half of
  that feature.
- The table is the answer to a question every future narrowing asks: *what may a filter drop?* A
  global option never may.
- It is small: a data table, its reasons and a conformance test. No emitter change.

## 5. Risks

- **A wrong "local"** is a silent coverage hole, so the default for an uncertain option is
  **global**. The table's value is that the doubt is written down once, with a reason, rather than
  decided per dispatch.
- The registry may not record where an option is read; proving locality may need a search of the
  emitter per option. That is the work, and it is bounded by the registry's size.

## 6. Sequencing

One change: the table, its conformance test, and the row. Row 720's step 2 follows it.
