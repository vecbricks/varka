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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** {@link VarkaRowFiles} against the tool it runs, {@code dev/varka_rows.py} (VARKA-653). */
@VarkaSuite
public final class VarkaRowFilesSuite {

  @Test
  @DisplayName("the rows tool's own cases pass in the test JVM's environment")
  void selfTest() {
    String printed = VarkaRowFiles.run("--self-test");
    assertTrue(printed.strip().endsWith("self-test: ok"), printed);
  }

  @Test
  @DisplayName("a view's path is the file under sql/varka, and it is there")
  void view() {
    Path coverage = VarkaRowFiles.view("coverage.json");
    assertEquals(Path.of(VarkaRowFiles.home(), "sql", "varka", "coverage.json"), coverage);
    assertTrue(Files.exists(coverage), coverage + " is missing");
  }

  @Test
  @DisplayName("a failing run of the tool is an exception that carries what it printed")
  void failure() {
    var e = assertThrows(IllegalStateException.class, () -> VarkaRowFiles.run("--no-such-mode"));
    assertTrue(e.getMessage().contains(" exited 2 in "), e.getMessage());
  }
}
