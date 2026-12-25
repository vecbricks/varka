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

package org.apache.spark.sql.catalyst.expressions.codegen.varka;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The test JVM's door to {@code dev/varka_rows.py} (VARKA-653). The three generated files a suite
 * renders and reads - {@code coverage.json}, {@code emitted_bytes.json} and
 * {@code width_audit.json} under {@code sql/varka} - are views: git ignores them, and the tool
 * assembles them from one record a coverage row under {@code sql/varka/rows}. A suite reads a
 * view through {@link #view}, which assembles the views first, and a suite that regenerates
 * writes through {@link #write}, which splits the rendered text into records.
 */
public final class VarkaRowFiles {

  /**
   * The tool takes seconds. It can wait for another test JVM's run on the same checkout, and must
   * end before the watchdog ends the whole JVM.
   */
  private static final long BUDGET_SECONDS = 180;

  private static boolean assembled;

  private VarkaRowFiles() {
  }

  /** The Spark home the tests run in. */
  static String home() {
    String home = System.getProperty("spark.test.home", System.getenv("SPARK_HOME"));
    if (home == null) {
      throw new IllegalStateException("spark.test.home or SPARK_HOME is not set.");
    }
    return home;
  }

  /** Writes the views from the records, once a JVM. */
  public static synchronized void views() {
    if (!assembled) {
      run("--views");
      assembled = true;
    }
  }

  /** The view {@code name} under {@code sql/varka}, assembled from the records first. */
  public static Path view(String name) {
    views();
    return Path.of(home(), "sql", "varka", name);
  }

  /**
   * Writes the records of {@code kind} ({@code coverage}, {@code bytes} or {@code audit}) from
   * {@code text}, the view as a suite renders it, and then the views. The text goes to the tool
   * in a file of its own, never through the view: another test JVM may write the views meanwhile.
   */
  public static synchronized void write(String kind, String text) {
    try {
      Path rendered = Files.createTempFile("varka-rows-", ".json");
      try {
        Files.writeString(rendered, text, StandardCharsets.UTF_8);
        run("--split", kind, "--from", rendered.toString());
      } finally {
        Files.deleteIfExists(rendered);
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Runs the tool with {@code args} in the Spark home, and returns what it printed. */
  static String run(String... args) {
    String home = home();
    var command = new ArrayList<String>(List.of("python3", "dev/varka_rows.py"));
    command.addAll(List.of(args));
    String shown = String.join(" ", command);
    var printed = new StringBuilder();
    try {
      var builder = new ProcessBuilder(command).directory(new File(home));
      var ended = VarkaChildProcess.runTool(shown, builder, BUDGET_SECONDS,
          line -> printed.append(line).append('\n'));
      if (ended.exitValue() != 0) {
        throw new IllegalStateException(
            shown + " exited " + ended.exitValue() + " in " + home + ":\n" + printed);
      }
      return printed.toString();
    } catch (IOException e) {
      throw new UncheckedIOException("cannot run " + shown + " in " + home, e);
    }
  }
}
