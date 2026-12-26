package io.safelang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * The stores {@code lsm}, {@code btree} and {@code dbm} return what was stored, on every target.
 */
class StoreTests {

  private static final String HEADER =
      """
      program test;
      import io;
      import std;
      import binary;
      import file;
      import lsm;
      string text(boolean present, bytes value) {
          return std:str(present) + "/" + binary:hex(value);
      }
      string show(LSM db, string key) { return text(lsm:has(db, key), lsm:get(db, key)); }
      string row(list<(string, bytes)> rows) {
          string line = "[";
          for entry in rows {
              const (key, value) = entry;
              line = line + key + "=" + binary:hex(value) + " ";
          }
          return line + "]";
      }
      """;

  private static final String ONE = "binary:pack(%d, 1)";

  @TempDir Path directory;

  private Path store() {
    return directory.resolve("db");
  }

  private String create(final String body) {
    return HEADER + "LSM db = lsm:create(\"%s\");\n".formatted(store()) + body;
  }

  private String open(final String body) {
    return HEADER + "LSM db = lsm:open(\"%s\");\n".formatted(store()) + body;
  }

  private void prints(final Target target, final String expected, final String source)
      throws Exception {
    assertEquals(expected, target.run(directory, source));
  }

  @ParameterizedTest
  @EnumSource
  void testValues(final Target target) throws Exception {
    final var show =
        """
        for key in ["ff", "empty", "zero", "none"] { io:println(show(db, key)); }
        """;
    final var expected = "true/ff\ntrue/\ntrue/00\nfalse/";
    prints(
        target,
        expected + "\n" + expected,
        create(
            """
            db = lsm:put(db, "ff", binary:pack(255, 1));
            db = lsm:put(db, "empty", binary:alloc(0));
            db = lsm:put(db, "zero", binary:alloc(1));
            """
                + show
                + "db = lsm:flush(db);\n"
                + show));
    prints(target, expected, open(show));
  }

  @ParameterizedTest
  @EnumSource
  void testNewestTableDecides(final Target target) throws Exception {
    final var show = "io:println(show(db, \"a\") + \" \" + show(db, \"b\"));\n";
    prints(
        target,
        "true/ false/\ntrue/ false/\nfalse/ true/09",
        create(
            """
            db = lsm:put(db, "a", binary:pack(7, 1));
            db = lsm:put(db, "b", binary:pack(8, 1));
            db = lsm:flush(db);
            db = lsm:put(db, "a", binary:alloc(0));
            db = lsm:remove(db, "b");
            """
                + show
                + "db = lsm:flush(db);\n"
                + show
                + """
                  db = lsm:remove(db, "a");
                  db = lsm:put(db, "b", binary:pack(9, 1));
                  """
                + show));
  }

  /**
   * What a store accepts, it can read, also if a block or the index is larger than a value can be.
   */
  @ParameterizedTest
  @EnumSource
  void testLimits(final Target target) throws Exception {
    final var show =
        """
        const string LONG = strings:repeat("l", 1024);
        void look() {
            LSM db = lsm:open("%s");
            io:println(std:len(lsm:get(db, LONG)));
            io:println(std:len(lsm:get(db, "large")));
            int found = 0;
            for i in 1000..4999 { found = if (lsm:has(db, "k" + std:str(i))) then found + 1 else found; }
            io:println(found);
            io:println(std:str(std:len(lsm:get(db, "k1234"))) + " " + std:str(std:len(lsm:get(db, "k1235"))));
            for key in ["k3000", "a", "k1500x", "z"] { io:println(lsm:has(db, key)); }
            io:println(std:len(lsm:scan(db, "k2990", "k3110", 1000)));
            for entry in lsm:scan(db, "l", "m", 9) {
                const (key, value) = entry;
                io:println(std:str(std:len(key)) + " " + std:str(std:len(value)));
            }
        }
        """
            .formatted(store());
    final var write =
        """
        LSM db = lsm:create("%s");
        for i in 1000..4999 { db = lsm:put(db, "k" + std:str(i), binary:alloc(if (i %% 9 == 1) then 20 else 0)); }
        db = lsm:put(db, "large", binary:alloc(1024));
        db = lsm:put(db, LONG, binary:alloc(1023));
        db = lsm:remove(db, "k3000");
        db = lsm:flush(db);
        look();
        """
            .formatted(store());
    final var header = HEADER.replace("import lsm;", "import lsm;\nimport strings;");
    final var expected =
        "1023\n1024\n3999\n20 0\nfalse\nfalse\nfalse\nfalse\n119\n5 1024\n1024 1023";
    assertEquals(expected, target.run(directory, "size=1024", header + show + write));
    assertEquals(expected, target.run(directory, "", header + show + "look();\n"));
  }

  /** The default limits permit many large values too. */
  @ParameterizedTest
  @EnumSource
  void testLargeValues(final Target target) throws Exception {
    prints(
        target,
        "1200000",
        create(
            """
            for i in 1..60 { db = lsm:put(db, "k" + std:str(i), binary:alloc(1200000)); }
            db = lsm:flush(db);
            io:println(std:len(lsm:get(db, "k3")));
            """));
  }

  /** A table that was written before the store read tables in parts. */
  @ParameterizedTest
  @EnumSource
  void testEarlierTable(final Target target) throws Exception {
    Files.createDirectory(store());
    Files.copy(Path.of("src/test/resources/stores/lsm.sst"), store().resolve("0.sst"));
    prints(
        target,
        "true/00000000\nfalse/\ntrue/\n1024\n200",
        open(
            """
            for key in ["k200", "k150", "k105"] { io:println(show(db, key)); }
            io:println(std:len(lsm:get(db, "large")));
            io:println(std:len(lsm:scan(db, "a", "z", 999)));
            """));
  }

  @ParameterizedTest
  @EnumSource
  void testFlushWithoutChanges(final Target target) throws Exception {
    prints(
        target,
        "0 false/",
        create(
            """
            db = lsm:flush(db);
            io:println(std:str(std:len(file:listdir("%s"))) + " " + show(db, "k"));
            """
                .formatted(store())));
  }

  @ParameterizedTest
  @EnumSource
  void testUnusualKeys(final Target target) throws Exception {
    final var count =
        """
        int found = 0;
        for i in 0..63 {
            found = if (lsm:has(db, "\\uFFFD" + std:str(i))) then found + 1 else found;
            found = if (lsm:has(db, "\\U0001F600" + std:str(i))) then found + 1 else found;
            found = if (lsm:has(db, "k" + std:str(i))) then found + 1 else found;
        }
        io:println(found);
        """;
    prints(
        target,
        "192",
        create(
            """
            for i in 0..63 {
                db = lsm:put(db, "\\uFFFD" + std:str(i), binary:pack(1, 1));
                db = lsm:put(db, "\\U0001F600" + std:str(i), binary:pack(2, 1));
                db = lsm:put(db, "k" + std:str(i), binary:pack(3, 1));
            }
            db = lsm:flush(db);
            """
                + count));
    // Every target reads what this one wrote.
    for (final var reader : Target.values()) {
      prints(reader, "192", open(count));
    }
  }

  @ParameterizedTest
  @EnumSource
  void testRemovalsAreWritten(final Target target) throws Exception {
    prints(
        target,
        "1 0",
        create(
            """
            for i in 1..10000 { db = lsm:remove(db, std:str(i)); }
            io:println(std:str(std:len(db.levels)) + " " + std:str(std:len(db.memtable)));
            """));
  }

  @ParameterizedTest
  @EnumSource
  void testScan(final Target target) throws Exception {
    prints(
        target,
        """
        [a= b=09 d=ff e=05 ]
        [b=09 d=ff ]
        [a= ]
        []
        []
        []
        [a= b=09 d=ff ]""",
        create(
            """
            db = lsm:put(db, "b", binary:pack(2, 1));
            db = lsm:put(db, "c", binary:pack(3, 1));
            db = lsm:put(db, "d", binary:pack(255, 1));
            db = lsm:flush(db);
            db = lsm:put(db, "b", binary:pack(9, 1));
            db = lsm:remove(db, "c");
            db = lsm:flush(db);
            db = lsm:put(db, "a", binary:alloc(0));
            db = lsm:put(db, "e", binary:pack(5, 1));
            io:println(row(lsm:scan(db, "", "z", 10)));
            io:println(row(lsm:scan(db, "b", "e", 10)));
            io:println(row(lsm:scan(db, "a", "z", 1)));
            io:println(row(lsm:scan(db, "a", "z", 0)));
            io:println(row(lsm:scan(db, "d", "b", 10)));
            io:println(row(lsm:scan(db, "f", "z", 10)));
            io:println(row(lsm:scan(db, "a", "z", 3)));
            """));
  }

  @ParameterizedTest
  @EnumSource
  void testScanOfManyRecords(final Target target) throws Exception {
    prints(
        target,
        "[k163=a3 k164=a4 k165=a5 ]\n200 100",
        create(
            """
            for i in 100..299 { db = lsm:put(db, "k" + std:str(i), binary:pack(i % 256, 1)); }
            db = lsm:flush(db);
            io:println(row(lsm:scan(db, "k163", "k166", 10)));
            const int all = std:len(lsm:scan(db, "", "z", 1000));
            io:println(std:str(all) + " " + std:str(std:len(lsm:scan(db, "k150", "k250", 1000))));
            """));
  }

  // ========== Damaged tables ==========

  private byte[] table() throws Exception {
    final var body = "db = lsm:put(db, \"key\", binary:pack(1, 1));\ndb = lsm:flush(db);\n";
    prints(Target.INTERPRETER, "", create(body));
    return Files.readAllBytes(store().resolve("0.sst"));
  }

  private void refused(final Target target, final byte[] bytes) throws Exception {
    Files.write(store().resolve("0.sst"), bytes);
    final var output = target.run(directory, open(""));
    assertTrue(output.startsWith("failed: "), output);
    assertTrue(output.contains("lsm: damaged or unknown table: 0.sst"), output);
  }

  @Test
  void testFormat() throws Exception {
    assertEquals(
        "0000000000000003"
            + "6b6579"
            + "01"
            + "0000000000000001"
            + "01" // record
            + "0000000000000000"
            + "0000000000000003"
            + "6b6579" // index
            + "0000000000000015"
            + "0000000000000001"
            + "000000004c525432",
        HexFormat.of().formatHex(table()));
  }

  @Test
  void testCutTable() throws Exception {
    final var bytes = table();
    for (int length = 0; length < bytes.length; length++) {
      refused(Target.INTERPRETER, Arrays.copyOf(bytes, length));
    }
  }

  @ParameterizedTest
  @EnumSource
  void testDamagedTable(final Target target) throws Exception {
    final var bytes = table();
    refused(target, new byte[0]);
    refused(target, Arrays.copyOf(bytes, bytes.length - 1));
    final var earlier = bytes.clone();
    earlier[bytes.length - 1] = 'I';
    refused(target, earlier);
    for (final var number : List.of(24, 16, 8)) {
      final var large = bytes.clone();
      large[bytes.length - number] = 127;
      refused(target, large);
      large[bytes.length - number] = -1;
      refused(target, large);
    }
    final var position = bytes.clone();
    ByteBuffer.wrap(position).putLong(bytes.length - 24, 1000);
    refused(target, position);
    final var count = bytes.clone();
    ByteBuffer.wrap(count).putLong(bytes.length - 16, 1000);
    refused(target, count);
  }

  // ========== btree and dbm ==========

  @ParameterizedTest
  @EnumSource
  void testEmptyValueInOtherStores(final Target target) throws Exception {
    prints(
        target,
        """
        true/ false/
        true/07 1
        true/ 1
        false/ 0
        true/ false/
        true/07 1
        true/ 1
        false/ 0""",
        """
        program test;
        import io;
        import std;
        import binary;
        import btree;
        import dbm;
        string text(boolean present, bytes value) { return std:str(present) + "/" + binary:hex(value); }
        const bytes k = binary:encode("k");
        const bytes n = binary:encode("none");
        BTree t = btree:create("%1$s.bt");
        t = btree:put(t, k, binary:alloc(0));
        io:println(text(btree:has(t, k), btree:get(t, k)) + " " + text(btree:has(t, n), btree:get(t, n)));
        t = btree:put(t, k, binary:pack(7, 1));
        io:println(text(btree:has(t, k), btree:get(t, k)) + " " + std:str(t.count));
        t = btree:put(t, k, binary:alloc(0));
        io:println(text(btree:has(t, k), btree:get(t, k)) + " " + std:str(t.count));
        t = btree:remove(t, k);
        io:println(text(btree:has(t, k), btree:get(t, k)) + " " + std:str(t.count));
        btree:close(t);
        DBM d = dbm:create("%1$s.dbm");
        d = dbm:put(d, "k", binary:alloc(0));
        io:println(text(dbm:has(d, "k"), dbm:get(d, "k")) + " " + text(dbm:has(d, "none"), dbm:get(d, "none")));
        d = dbm:put(d, "k", binary:pack(7, 1));
        io:println(text(dbm:has(d, "k"), dbm:get(d, "k")) + " " + std:str(d.count));
        d = dbm:put(d, "k", binary:alloc(0));
        io:println(text(dbm:has(d, "k"), dbm:get(d, "k")) + " " + std:str(d.count));
        d = dbm:remove(d, "k");
        io:println(text(dbm:has(d, "k"), dbm:get(d, "k")) + " " + std:str(d.count));
        dbm:close(d);
        """
            .formatted(directory.resolve("other")));
  }

  private static final String OTHERS =
      """
      program test;
      import io;
      import std;
      import binary;
      import hash;
      import strings;
      import collections;
      import btree;
      import dbm;
      bytes key(string letter, int size) { return binary:encode(strings:repeat(letter, size)); }
      """;

  @ParameterizedTest
  @EnumSource
  void testLongChain(final Target target) throws Exception {
    prints(
        target,
        "70 0\n0 70\n35 0",
        OTHERS
            + """
            int missing(DBM d, list<string> names, int size) {
                int result = 0;
                for name in names {
                    result = result + (if (binary:length(dbm:get(d, name)) == size && dbm:has(d, name)) then 0 else 1);
                }
                return result;
            }
            DBM d = dbm:create("%1$s");
            list<string> names = [];
            int i = 0;
            // All keys are in the first bucket, and each value needs a page of its own.
            while (std:len(names) < 70) bound (100000) {
                const string name = "k" + std:str(i);
                names = if (hash:fnv(binary:encode(name)) %% d.buckets == 0) then collections:append(names, name) else names;
                i = i + 1;
            }
            for name in names { d = dbm:put(d, name, binary:alloc(2100)); }
            io:println(std:str(d.count) + " " + std:str(missing(d, names, 2100)));
            for name in names { d = dbm:put(d, name, binary:alloc(2200)); }
            io:println(std:str(missing(d, names, 2100) - 70) + " " + std:str(d.count));
            for j in 0..34 { d = dbm:remove(d, names[69 - j]); }
            dbm:close(d);
            DBM e = dbm:open("%1$s");
            io:println(std:str(e.count) + " " + std:str(missing(e, collections:slice(names, 0, 35), 2200)));
            dbm:close(e);
            """
                .formatted(directory.resolve("chain")));
  }

  /** A value that is too large must not remove the old one. */
  @ParameterizedTest
  @EnumSource
  void testTooLargeInOtherStores(final Target target) throws Exception {
    final var file = directory.resolve("large");
    final var tree =
        """
        BTree t = btree:%s("%s");
        t = btree:put(t, key("a", %d), binary:alloc(%d));
        io:println(binary:length(btree:get(t, key("a", %d))));
        btree:close(t);
        """;
    final var hashed =
        """
        DBM d = dbm:%s("%s");
        d = dbm:put(d, strings:repeat("a", %d), binary:alloc(%d));
        io:println(binary:length(dbm:get(d, strings:repeat("a", %d))));
        dbm:close(d);
        """;
    for (final var form : List.of(tree, hashed)) {
      final var name = form.equals(tree) ? "btree" : "dbm";
      final var most = name + ": a key with its value can have at most 4056 bytes";
      prints(target, "4055", OTHERS + form.formatted("create", file, 1, 4055, 1));
      final var refused = target.run(directory, OTHERS + form.formatted("open", file, 1, 4056, 1));
      assertTrue(refused.contains(most), refused);
      final var read = form.replaceFirst("(?m)^. = .*:put.*\n", "");
      prints(target, "4055", OTHERS + read.formatted("open", file, 1));
    }
    prints(target, "8", OTHERS + tree.formatted("create", file, 4048, 8, 4048));
    final var refused =
        target.run(directory, OTHERS + tree.formatted("create", file, 4049, 0, 4049));
    assertTrue(refused.contains("and the key alone 4048"), refused);
  }

  /** Writes a program that stores entries of random sizes in a btree, and what it must print. */
  private String sizes(final long seed, final int count, final StringBuilder expected) {
    final var random = new Random(seed);
    final var map = new TreeMap<String, Integer>();
    final var program = new StringBuilder(OTHERS);
    program.append("BTree t = btree:create(\"%s\");\n".formatted(directory.resolve("sizes")));
    for (int i = 0; i < count; i++) {
      final var letter = String.valueOf((char) ('a' + random.nextInt(26)));
      final var length = 1 + random.nextInt(random.nextBoolean() ? 4 : 4048);
      final var room = 4056 - length;
      final var size = random.nextInt(random.nextBoolean() ? Math.min(room, 40) + 1 : room + 1);
      if (random.nextInt(8) == 0 && !map.isEmpty()) {
        final var key = map.ceilingKey(letter) != null ? map.ceilingKey(letter) : map.firstKey();
        map.remove(key);
        program.append(
            "t = btree:remove(t, key(\"%s\", %d));\n".formatted(key.charAt(0), key.length()));
        continue;
      }
      map.put(letter.repeat(length), size);
      program.append(
          "t = btree:put(t, key(\"%s\", %d), binary:alloc(%d));\n".formatted(letter, length, size));
    }
    program.append(
        """
        io:println(t.count);
        btree:close(t);
        t = btree:open("%s");
        for entry in btree:scan(t, key("a", 0), key("~", 1), 10000) {
            const (k, v) = entry;
            const string name = binary:decode(k);
            io:println(name[0] + std:str(std:len(k)) + " " + std:str(binary:length(v)) + " "
                + std:str(btree:has(t, k)) + " " + std:str(binary:length(btree:get(t, k))));
        }
        """
            .formatted(directory.resolve("sizes")));
    expected.append(map.size());
    map.forEach(
        (key, size) ->
            expected.append(
                "\n%s%d %d true %d".formatted(key.charAt(0), key.length(), size, size)));
    return program.toString();
  }

  @ParameterizedTest
  @EnumSource
  void testSizes(final Target target) throws Exception {
    final var expected = new StringBuilder();
    final var source = sizes(1, 120, expected);
    prints(target, expected.toString(), source);
  }

  @Test
  void testManySizes() throws Exception {
    for (int seed = 2; seed < 30; seed++) {
      final var expected = new StringBuilder();
      final var source = sizes(seed, 300, expected);
      prints(Target.INTERPRETER, expected.toString(), source);
    }
  }

  /** A scan reads every leaf, however many there are. */
  @Test
  void testScanOfManyLeaves() throws Exception {
    prints(
        Target.INTERPRETER,
        "1100",
        OTHERS
            + """
            BTree t = btree:create("%s");
            for i in 1..1100 { t = btree:put(t, binary:encode(strings:padleft(std:str(i), 4, "0")), binary:alloc(2100)); }
            io:println(std:len(btree:scan(t, key("0", 1), key("~", 1), 10000)));
            """
                .formatted(directory.resolve("leaves")));
  }

  // ========== Random operations ==========

  private static final List<String> KEYS =
      List.of("", "a", "ab", "b", "c", "\u00e9", "\ud7ff", "\ue000", "\ufffd", "\ud83d\ude00");

  private static final Comparator<String> ORDER =
      Comparator.comparing(key -> key.getBytes(StandardCharsets.UTF_8), Arrays::compareUnsigned);

  private static String hex(final byte[] value) {
    return HexFormat.of().formatHex(value);
  }

  private static byte[] value(final Random random) {
    return switch (random.nextInt(4)) {
      case 0 -> new byte[0];
      case 1 -> new byte[] {(byte) 255};
      default -> new byte[] {(byte) random.nextInt(256)};
    };
  }

  /** Writes a random program and what a sorted map says it must print. */
  private String random(final long seed, final StringBuilder expected) {
    final var random = new Random(seed);
    final var map = new TreeMap<String, byte[]>(ORDER);
    final var program = new StringBuilder();
    for (int i = 0; i < 150; i++) {
      final var key = KEYS.get(random.nextInt(KEYS.size()));
      switch (random.nextInt(10)) {
        case 0, 1, 2, 3 -> {
          final var value = value(random);
          map.put(key, value);
          final var bytes = value.length == 0 ? "binary:alloc(0)" : ONE.formatted(value[0] & 0xFF);
          program.append("db = lsm:put(db, \"%s\", %s);\n".formatted(key, bytes));
        }
        case 4, 5 -> {
          map.remove(key);
          program.append("db = lsm:remove(db, \"%s\");\n".formatted(key));
        }
        case 6 -> program.append("db = lsm:flush(db);\n");
        case 7 ->
            program.append("db = lsm:flush(db);\ndb = lsm:open(\"%s\");\n".formatted(store()));
        case 8 -> {
          final var value = map.getOrDefault(key, new byte[0]);
          expected.append(map.containsKey(key)).append('/').append(hex(value)).append('\n');
          program.append("io:println(show(db, \"%s\"));\n".formatted(key));
        }
        default -> {
          final var end = KEYS.get(random.nextInt(KEYS.size()));
          final var limit = random.nextInt(6);
          expected.append('[');
          if (ORDER.compare(key, end) < 0) {
            map.subMap(key, end).entrySet().stream()
                .limit(limit)
                .forEach(
                    entry ->
                        expected
                            .append(entry.getKey())
                            .append('=')
                            .append(hex(entry.getValue()))
                            .append(' '));
          }
          expected.append("]\n");
          program.append(
              "io:println(row(lsm:scan(db, \"%s\", \"%s\", %d)));\n".formatted(key, end, limit));
        }
      }
    }
    return create(program.toString());
  }

  @ParameterizedTest
  @EnumSource
  void testRandomOperations(final Target target) throws Exception {
    final var expected = new StringBuilder();
    final var source = random(1, expected) + "db = lsm:flush(db);\n";
    prints(target, expected.toString().stripTrailing(), source);
    // Every target reads what this one wrote.
    final var all = open("io:println(row(lsm:scan(db, \"\", \"\\U0010FFFF\", 100)));\n");
    final var content = target.run(directory, all);
    assertTrue(content.startsWith("[") && content.contains("="), content);
    for (final var reader : Target.values()) {
      prints(reader, content, all);
    }
  }

  @Test
  void testManyRandomOperations() throws Exception {
    for (int seed = 2; seed < 40; seed++) {
      final var expected = new StringBuilder();
      final var source = random(seed, expected).replace(store().toString(), store() + "" + seed);
      prints(Target.INTERPRETER, expected.toString().stripTrailing(), source);
    }
    assertFalse(Files.exists(store()));
  }

  private List<String> tables() throws Exception {
    try (var files = Files.list(store())) {
      return files.map(file -> file.getFileName().toString()).sorted().toList();
    }
  }

  @ParameterizedTest
  @EnumSource
  void testCompact(final Target target) throws Exception {
    final var show = "io:println(row(lsm:scan(db, \"\", \"z\", 9))); io:println(db.levels);\n";
    prints(
        target,
        "[]\n[]\n[a=02 c=05 d= ]\n[3.sst]\nfalse/\nfalse/",
        create(
            """
            db = lsm:compact(db);
            io:println(row(lsm:scan(db, "", "z", 9))); io:println(db.levels);
            db = lsm:put(db, "a", binary:pack(1, 1)); db = lsm:put(db, "b", binary:pack(1, 1));
            db = lsm:flush(db);
            db = lsm:put(db, "a", binary:pack(2, 1)); db = lsm:remove(db, "b");
            db = lsm:put(db, "c", binary:pack(4, 1));
            db = lsm:flush(db);
            db = lsm:put(db, "c", binary:pack(5, 1)); db = lsm:put(db, "d", binary:alloc(0));
            db = lsm:remove(db, "never");
            db = lsm:compact(db);
            """
                + show
                + "io:println(show(db, \"b\")); io:println(show(db, \"never\"));\n"));
    assertEquals(List.of("3.sst"), tables());
    // Reopened, changed and compacted again, until nothing is left
    prints(
        target,
        "[a=02 c=05 d= ]\n[3.sst]\n[]\n[]\n[e=07 ]\n[7.sst]",
        open(
            show
                + """
                for key in ["a", "c", "d"] { db = lsm:remove(db, key); }
                db = lsm:compact(db);
                """
                + show
                + "db = lsm:compact(lsm:put(db, \"e\", binary:pack(7, 1)));\n"
                + show));
    assertEquals(List.of("7.sst"), tables());
  }

  /** If the program stops while it deletes the old tables, the store still has the same values. */
  @Test
  void testCompactStopped() throws Exception {
    final var target = Target.values()[0];
    target.run(
        directory,
        create(
            """
            for i in 0..3 {
                for j in 0..5 {
                    string key = std:str((i * 3 + j) % 8);
                    db = if (j % 2 == 0) then lsm:put(db, key, binary:pack(i * 8 + j, 1)) else lsm:remove(db, key);
                }
                db = lsm:flush(db);
            }
            """));
    final var saved = directory.resolve("saved");
    Files.createDirectory(saved);
    for (final var name : tables()) Files.copy(store().resolve(name), saved.resolve(name));
    final var show =
        "for i in 0..8 { io:println(show(db, std:str(i))); }"
            + " io:println(row(lsm:scan(db, \"\", \"z\", 9)));\n";
    final var expected = target.run(directory, open(show));
    target.run(directory, open("db = lsm:compact(db);"));
    assertEquals(List.of("4.sst"), tables());
    for (int kept = 3; kept >= 0; kept--) {
      final var name = kept + ".sst";
      Files.copy(saved.resolve(name), store().resolve(name));
      assertEquals(expected, target.run(directory, open(show)), name);
    }
  }

  /** Keys and values that do not fit into the part of a table that is read at once. */
  @ParameterizedTest
  @EnumSource
  void testCompactLargeRecords(final Target target) throws Exception {
    prints(
        target,
        "601\ntrue\ntrue\n1",
        create(
                """
            for i in 0..300 {
                db = lsm:put(db, "k" + std:str(i), binary:alloc(i * 11));
                db = lsm:put(db, strings:repeat("long", i * 2) + "x", binary:pack(i % 256, 1));
                db = if (i % 100 == 99) then lsm:flush(db) else db;
            }
            for i in 0..0 { db = lsm:remove(db, "k0"); }
            list<(string, bytes)> before = lsm:scan(db, "", "z", 10000);
            db = lsm:compact(db);
            io:println(std:len(before));
            io:println(before == lsm:scan(db, "", "z", 10000));
            LSM again = lsm:open(db.directory);
            boolean same = true;
            for entry in before {
                const (key, value) = entry;
                same = same && lsm:has(again, key) && lsm:get(again, key) == value;
            }
            io:println(same);
            io:println(std:len(db.levels));
            """)
            .replace("import lsm;", "import lsm;\nimport strings;"));
  }
}
