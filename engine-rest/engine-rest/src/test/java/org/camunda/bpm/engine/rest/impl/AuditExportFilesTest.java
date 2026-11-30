/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright Fasti BPM contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.camunda.bpm.engine.rest.impl;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;

import org.junit.Test;

/** Fasti: export files left behind by aborted responses are removed by the next export. */
public class AuditExportFilesTest {

  @Test
  public void shouldDeleteExportFilesOlderThanAnHour() throws Exception {
    Path stale = Files.createTempFile(AuditRestServiceImpl.EXPORT_FILE_PREFIX, ".csv");
    Path fresh = Files.createTempFile(AuditRestServiceImpl.EXPORT_FILE_PREFIX, ".csv");
    Path other = Files.createTempFile("not-an-export-", ".csv");
    try {
      FileTime old = FileTime.from(Instant.now().minus(Duration.ofHours(2)));
      Files.setLastModifiedTime(stale, old);
      Files.setLastModifiedTime(other, old);

      AuditRestServiceImpl.deleteStaleExports();

      assertThat(stale).doesNotExist();
      assertThat(fresh).exists();
      assertThat(other).exists();
    } finally {
      Files.deleteIfExists(stale);
      Files.deleteIfExists(fresh);
      Files.deleteIfExists(other);
    }
  }
}
