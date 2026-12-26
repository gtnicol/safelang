package io.safelang.bytecode;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.zip.CRC32;

/**
 * Deserializes a .safeb binary file into a BytecodeModule. The file may come from anybody: it is
 * checked completely, and a file that breaks a rule is refused.
 */
public class BytecodeReader {

  private static final int HEADER = 36;

  /** Read a BytecodeModule from an input stream. */
  public BytecodeModule read(final InputStream in) throws IOException {
    final var raw = in.readNBytes(BytecodeModule.MAX_BYTES + 1);
    if (raw.length > BytecodeModule.MAX_BYTES) {
      throw invalid("the file has more than " + BytecodeModule.MAX_BYTES + " bytes");
    }
    try {
      final var module = parse(raw);
      Verifier.verify(module);
      return module;
    } catch (final EOFException exception) {
      throw invalid("the file ends too early");
    } catch (final CharacterCodingException exception) {
      throw invalid("a text is not UTF-8");
    }
  }

  private static BytecodeModule parse(final byte[] raw) throws IOException {
    final var stream = new DataInputStream(new ByteArrayInputStream(raw));
    final var module = new BytecodeModule();
    final var pool = module.pool();

    // Read Header (36 bytes)
    final var magic = new byte[4];
    stream.readFully(magic);
    if (!Arrays.equals(magic, BytecodeModule.MAGIC)) {
      throw new BytecodeException("Invalid magic number — not a .safeb file");
    }

    final var version = stream.readUnsignedShort();
    if (version != BytecodeModule.VERSION) {
      throw new BytecodeException(
          "Unsupported bytecode version: "
              + version
              + " (expected "
              + BytecodeModule.VERSION
              + "). Compile the program again.");
    }

    module.setLocals(stream.readUnsignedShort());
    final var constants = stream.readInt();
    final var types = stream.readInt();
    final var enums = stream.readInt();
    final var functions = stream.readInt();
    final var globals = stream.readInt();
    final var body = stream.readInt();
    final var expected = stream.readInt(); // CRC32 checksum

    // Verify checksum over the body (everything after the 36-byte header)
    final var checksum = new CRC32();
    checksum.update(raw, HEADER, raw.length - HEADER);
    final var actual = (int) checksum.getValue();
    if (actual != expected) {
      throw new BytecodeException(
          "Bytecode checksum mismatch — file may be corrupted (expected "
              + Integer.toHexString(expected)
              + ", got "
              + Integer.toHexString(actual)
              + ")");
    }

    // Read Constant Pool
    fits(stream, constants, 3);
    for (int i = 0; i < constants; i++) {
      final var tag = stream.readUnsignedByte();
      final var index =
          switch (tag) {
            case ConstantPool.TAG_INT -> pool.addInt(stream.readLong());
            case ConstantPool.TAG_FLOAT -> pool.addFloat(stream.readDouble());
            case ConstantPool.TAG_STRING -> pool.addString(text(stream));
            case ConstantPool.TAG_NAME -> pool.addName(text(stream));
            default -> throw new BytecodeException("Unknown constant pool tag: " + tag);
          };
      // The pool returns the earlier index for a value that it already has.
      if (index != i) throw invalid("constant " + i + " is there twice");
    }

    // Read Type Definitions
    fits(stream, types, 4);
    for (int i = 0; i < types; i++) {
      final var index = stream.readUnsignedShort();
      final var fields = new ArrayList<TypeDefinition.FieldInfo>();
      final var width = stream.readUnsignedShort();
      for (int j = 0; j < width; j++) {
        final var slot = stream.readUnsignedShort();
        fields.add(new TypeDefinition.FieldInfo(pool.getString(slot), slot, tag(stream)));
      }
      module.add(new TypeDefinition(pool.getString(index), index, fields));
    }

    // Read Enum Definitions
    fits(stream, enums, 4);
    for (int i = 0; i < enums; i++) {
      final var index = stream.readUnsignedShort();
      final var variants = new ArrayList<EnumInfo.VariantInfo>();
      final var count = stream.readUnsignedShort();
      for (int j = 0; j < count; j++) {
        final var slot = stream.readUnsignedShort();
        final var width = stream.readUnsignedByte();
        final var tags = new ArrayList<Integer>();
        for (int k = 0; k < width; k++) {
          tags.add(tag(stream));
        }
        variants.add(new EnumInfo.VariantInfo(pool.getString(slot), slot, tags));
      }
      module.add(new EnumInfo(pool.getString(index), index, variants));
    }

    // Read Function Table
    fits(stream, functions, 13);
    for (int i = 0; i < functions; i++) {
      final var index = stream.readUnsignedShort();
      final var parameters = stream.readUnsignedShort();
      final var locals = stream.readUnsignedShort();
      final var code = code(stream, stream.readInt());
      final var requires = contract(stream);
      final var ensures = contract(stream);
      final var decreases = contract(stream);
      module.add(
          new FunctionDefinition(
              pool.getString(index),
              index,
              parameters,
              locals,
              code,
              requires,
              ensures,
              decreases));
    }

    // Read Global Variables
    fits(stream, globals, 3);
    for (int i = 0; i < globals; i++) {
      final var index = stream.readUnsignedShort();
      module.add(new BytecodeModule.GlobalVarInfo(pool.getString(index), index, flag(stream)));
    }

    // Read Main Bytecode
    module.setMain(code(stream, body));
    if (stream.available() > 0) throw invalid("there are bytes after the main code");
    return module;
  }

  /** Refuse a number of entries that cannot be in the rest of the file. */
  private static void fits(final DataInputStream stream, final int count, final int size)
      throws IOException {
    if (count < 0 || (long) count * size > stream.available()) {
      throw invalid(count + " entries do not fit into the rest of the file");
    }
  }

  private static byte[] code(final DataInputStream stream, final int length) throws IOException {
    fits(stream, length, 1);
    return stream.readNBytes(length);
  }

  private static byte[] contract(final DataInputStream stream) throws IOException {
    return flag(stream) ? code(stream, stream.readInt()) : null;
  }

  private static boolean flag(final DataInputStream stream) throws IOException {
    final var value = stream.readUnsignedByte();
    if (value > 1) throw invalid("expected 0 or 1 but found " + value);
    return value == 1;
  }

  private static int tag(final DataInputStream stream) throws IOException {
    final var tag = stream.readUnsignedByte();
    if (tag > TypeDefinition.TYPE_VOID) throw invalid("unknown type tag " + tag);
    return tag;
  }

  private static String text(final DataInputStream stream) throws IOException {
    final var bytes = code(stream, stream.readUnsignedShort());
    return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
  }

  private static BytecodeException invalid(final String reason) {
    return new BytecodeException("Invalid bytecode: " + reason);
  }

  /** Read a BytecodeModule from a file. */
  public BytecodeModule load(final String filename) throws IOException {
    try (var stream = new FileInputStream(filename);
        var buffered = new BufferedInputStream(stream)) {
      return read(buffered);
    }
  }
}
