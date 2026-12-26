package io.safelang.bytecode;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.CRC32;

/** Serializes a BytecodeModule to the .safeb binary file format. */
public class BytecodeWriter {

  /** Write a BytecodeModule to an output stream. */
  public void write(final BytecodeModule module, final OutputStream out) throws IOException {
    // Write body to buffer, then compute checksum
    final var body = new ByteArrayOutputStream();
    body(module, new DataOutputStream(body));
    final var bytes = body.toByteArray();

    final var checksum = new CRC32();
    checksum.update(bytes);

    final var stream = new DataOutputStream(out);
    // Header (36 bytes = 32 + 4 for checksum)
    stream.write(BytecodeModule.MAGIC); // 4 bytes
    stream.writeShort(BytecodeModule.VERSION); // 2 bytes
    stream.writeShort(module.locals()); // 2 bytes
    stream.writeInt(module.pool().size()); // 4 bytes
    stream.writeInt(module.types().size()); // 4 bytes
    stream.writeInt(module.enums().size()); // 4 bytes
    stream.writeInt(module.functions().size()); // 4 bytes
    stream.writeInt(module.globals().size()); // 4 bytes
    stream.writeInt(module.main().length); // 4 bytes
    stream.writeInt((int) checksum.getValue()); // 4 bytes — CRC32

    stream.write(bytes);
    stream.flush();
  }

  private static void text(final DataOutputStream stream, final String value) throws IOException {
    // Half of a character has no UTF-8 form. getBytes would write "?" instead.
    if (!StandardCharsets.UTF_8.newEncoder().canEncode(value)) {
      throw new BytecodeException("A text cannot be written as UTF-8: half of a character");
    }
    final var bytes = value.getBytes(StandardCharsets.UTF_8);
    limit("A text or name", bytes.length, 0xFFFF);
    stream.writeShort(bytes.length);
    stream.write(bytes);
  }

  private static void limit(final String subject, final int value, final int maximum) {
    if (value > maximum) {
      throw new BytecodeException(
          subject + " is too large for the bytecode target: " + value + " exceeds " + maximum);
    }
  }

  private static void slots(final String function, final int count) {
    if (count > BytecodeModule.MAX_LOCALS) {
      throw BytecodeChunk.tooLarge(
          function, count + " local slots exceed " + BytecodeModule.MAX_LOCALS);
    }
  }

  private void body(final BytecodeModule module, final DataOutputStream stream) throws IOException {
    final var pool = module.pool();
    final var types = module.types();
    final var enums = module.enums();
    final var functions = module.functions();
    final var globals = module.globals();
    final var main = module.main();

    slots(null, module.locals());
    limit("The constant pool", pool.size(), 0x10000);

    // Constant Pool
    for (final var entry : pool.entries()) {
      stream.writeByte(entry.tag());
      if (entry instanceof ConstantPool.IntEntry(long value)) {
        stream.writeLong(value);
      } else if (entry instanceof ConstantPool.FloatEntry(double value)) {
        stream.writeDouble(value);
      } else if (entry instanceof ConstantPool.StringEntry(String value)) {
        text(stream, value);
      } else if (entry instanceof ConstantPool.NameEntry(String value)) {
        text(stream, value);
      }
    }

    // Type Definitions
    for (final var type : types) {
      limit("Type '" + type.name() + "'", type.fields().size(), 0xFFFF);
      stream.writeShort(type.index());
      stream.writeShort(type.fields().size());
      for (final var field : type.fields()) {
        stream.writeShort(field.index());
        stream.writeByte(field.tag());
      }
    }

    // Enum Definitions
    for (final var entry : enums) {
      limit("Enum '" + entry.name() + "'", entry.variants().size(), 0xFFFF);
      stream.writeShort(entry.index());
      stream.writeShort(entry.variants().size());
      for (final var variant : entry.variants()) {
        limit("Variant '" + variant.name() + "'", variant.tags().size(), 0xFF);
        stream.writeShort(variant.index());
        stream.writeByte(variant.tags().size());
        for (final var tag : variant.tags()) {
          stream.writeByte(tag);
        }
      }
    }

    // Function Table
    for (final var function : functions) {
      limit("The parameter list of '" + function.name() + "'", function.parameters(), 0xFF);
      slots(function.name(), function.locals());
      stream.writeShort(function.index());
      stream.writeShort(function.parameters());
      stream.writeShort(function.locals());
      final var bytecode = function.bytecode();
      stream.writeInt(bytecode != null ? bytecode.length : 0);
      if (bytecode != null) {
        stream.write(bytecode);
      }

      // Requires contract
      stream.writeByte(function.hasRequires() ? 1 : 0);
      if (function.hasRequires()) {
        final var requires = function.requires();
        stream.writeInt(requires.length);
        stream.write(requires);
      }

      // Ensures contract
      stream.writeByte(function.hasEnsures() ? 1 : 0);
      if (function.hasEnsures()) {
        final var ensures = function.ensures();
        stream.writeInt(ensures.length);
        stream.write(ensures);
      }

      // Decreases clause
      stream.writeByte(function.hasDecreases() ? 1 : 0);
      if (function.hasDecreases()) {
        final var decreases = function.decreases();
        stream.writeInt(decreases.length);
        stream.write(decreases);
      }
    }

    // Global Variables
    for (final var global : globals) {
      stream.writeShort(global.index());
      stream.writeByte(global.isConst() ? 1 : 0);
    }

    // Main Bytecode
    stream.write(main);
  }

  /** Write a BytecodeModule to a file. */
  public void save(final BytecodeModule module, final String filename) throws IOException {
    final var stream = new ByteArrayOutputStream();
    write(module, stream);
    limit("The program", stream.size(), BytecodeModule.MAX_BYTES);
    Files.write(Path.of(filename), stream.toByteArray());
  }
}
