/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.spark.sql.execution.benchmark;

/**
 * {@link VarkaPartialProjectionProbe} under a name Spark's benchmark runner takes. The runner,
 * {@code org.apache.spark.benchmark.Benchmarks}, runs only classes whose names end in
 * {@code Benchmark}, so {@code benchmark.yml} cannot dispatch the probe by its own name. This class
 * adds nothing: it runs the probe's queries, and its results files are named after this class
 * ({@code VarkaPartialProjectionProbeBenchmark-jdk25-results.txt}, and {@code -128bit-} at two
 * lanes), where a laptop run of the probe itself writes {@code VarkaPartialProjectionProbe-}
 * files. It exists so that the probe can be measured on the runner the row's decisions are read
 * from (VARKA-613, question 3 of section 10). A broad dispatch ({@code class=*}) also runs it.
 */
public class VarkaPartialProjectionProbeBenchmark extends VarkaPartialProjectionProbe {
}
