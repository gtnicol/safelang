package io.safelang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Recovery and generation numbering of the {@code lsm} module across reopen. */
class LSMTests {

  private static final String HEADER =
      """
      program test;
      import io;
      import lsm;
      import binary;
      """;

  @TempDir Path directory;

  private String store() {
    return directory.resolve("db").toString();
  }

  /** Write {@code count} generations of key "k", each holding its own generation number. */
  private String generations(final int count) {
    return HEADER
        + """
          LSM db = lsm:create("%s");
          for i in 0..%d {
              db = lsm:put(db, "k", binary:pack(i, 1));
              db = lsm:flush(db);
          }
          """
            .formatted(store(), count - 1);
  }

  private String reopened(final String body) {
    return HEADER + "LSM db = lsm:open(\"" + store() + "\");\n" + body;
  }

  private static final String READ = "io:println(binary:get(lsm:get(db, \"k\"), 0));\n";

  @Test
  void testReopenReadsNewestGeneration() {
    TestHelper.run(generations(11));
    assertEquals("10", TestHelper.run(reopened(READ)));
    assertEquals("10", TestHelper.bytecode(reopened(READ)));
    assertEquals("10", TestHelper.jvm(reopened(READ)));
  }

  @Test
  void testReopenReadsNewestOfMoreThanOneHundredGenerations() {
    TestHelper.run(generations(102));
    assertEquals("101", TestHelper.run(reopened(READ)));
  }

  @Test
  void testFlushAfterGapDoesNotOverwrite() throws IOException {
    TestHelper.run(generations(5));
    Files.delete(directory.resolve("db/1.sst"));
    final var before = Files.readAllBytes(directory.resolve("db/4.sst"));
    TestHelper.run(reopened("db = lsm:put(db, \"k\", binary:pack(77, 1));\ndb = lsm:flush(db);\n"));
    assertEquals(before.length, Files.readAllBytes(directory.resolve("db/4.sst")).length);
    assertTrue(Files.exists(directory.resolve("db/5.sst")));
    assertEquals("77", TestHelper.run(reopened(READ)));
  }

  @Test
  void testDeletionSurvivesReopen() {
    TestHelper.run(generations(11) + "db = lsm:remove(db, \"k\");\ndb = lsm:flush(db);\n");
    assertEquals("0", TestHelper.run(reopened("io:println(binary:length(lsm:get(db, \"k\")));\n")));
  }

  @Test
  void testCreateRejectsExistingStore() {
    TestHelper.run(generations(2));
    final var source = HEADER + "LSM db = lsm:create(\"" + store() + "\");\n";
    final var error = assertThrows(RuntimeException.class, () -> TestHelper.run(source));
    assertTrue(error.getMessage().contains("lsm:open"), error.getMessage());
  }

  @Test
  void testCreateAcceptsEmptyDirectory() throws IOException {
    Files.createDirectory(directory.resolve("db"));
    TestHelper.run(generations(1));
    assertEquals("0", TestHelper.run(reopened(READ)));
  }

  @Test
  void testOpenRejectsMalformedTableName() throws IOException {
    TestHelper.run(generations(2));
    for (final var name : new String[] {"backup.sst", "01.sst", ".sst"}) {
      final var file = Files.createFile(directory.resolve("db").resolve(name));
      final var error =
          assertThrows(RuntimeException.class, () -> TestHelper.run(reopened(READ)), name);
      assertTrue(error.getMessage().contains("table name"), error.getMessage());
      Files.delete(file);
    }
  }
}
