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

import java.nio.file.Path;

/**
 * Where the census and the cast matrix are: the files of the current milestone, which
 * {@code dev/varka_census.py} writes. Its {@code --check} holds {@link #MILESTONE} to its
 * own {@code CURRENT}.
 */
public final class VarkaCensusFiles {

  /** The folder under {@code sql/varka/plans} that holds the current milestone's files. */
  public static final String MILESTONE = "m9";

  private VarkaCensusFiles() {
  }

  /** The file {@code name} of the current milestone, under the Spark home {@code home}. */
  public static Path of(String home, String name) {
    return Path.of(home, "sql", "varka", "plans", MILESTONE, name);
  }
}
