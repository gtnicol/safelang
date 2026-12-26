package io.safelang.bytecode;

import java.util.Arrays;

/**
 * Growable byte array for emitting bytecode instructions. A number that does not fit into its field
 * is an error.
 */
public class BytecodeChunk {

  private final String owner;
  private byte[] data;
  private int size;

  /**
   * @param owner the function that the code belongs to, or null for the main code
   */
  public BytecodeChunk(final String owner) {
    this.owner = owner;
    this.data = new byte[256];
    this.size = 0;
  }

  /** Current write position (next byte offset) */
  public int position() {
    return size;
  }

  /** Emit a single byte */
  public void emitByte(final int b) {
    limit(b, 0xFF);
    ensure(1);
    data[size++] = (byte) b;
  }

  /** Emit an opcode (1 byte) */
  public void emitOpcode(final OpCode op) {
    emitByte(op.code());
  }

  /** Emit a 2-byte unsigned short (big-endian) */
  public void emitShort(final int value) {
    limit(value, 0xFFFF);
    ensure(2);
    data[size++] = (byte) ((value >> 8) & 0xFF);
    data[size++] = (byte) (value & 0xFF);
  }

  /** Emit opcode + 2-byte operand */
  public void emitOpShort(final OpCode op, final int operand) {
    emitOpcode(op);
    emitShort(operand);
  }

  /** Emit a placeholder for a 2-byte jump offset, returns the offset position for patching */
  public int emitJumpPlaceholder(final OpCode opcode) {
    emitOpcode(opcode);
    final var position = size;
    emitShort(0); // placeholder
    return position;
  }

  /** Let the jump whose 2-byte offset is at {@code position} end at {@code target}. */
  public void patch(final int position, final int target) {
    final var offset = target - (position + 2);
    if (offset < Short.MIN_VALUE || offset > Short.MAX_VALUE) {
      throw tooLarge(owner, "a jump spans " + Math.abs(offset) + " bytes");
    }
    data[position] = (byte) ((offset >> 8) & 0xFF);
    data[position + 1] = (byte) (offset & 0xFF);
  }

  private void limit(final int value, final int maximum) {
    if (value < 0) throw new BytecodeException("Negative operand: " + value);
    if (value > maximum) throw tooLarge(owner, value + " exceeds " + maximum);
  }

  static BytecodeException tooLarge(final String owner, final String reason) {
    final var subject =
        owner == null ? "The main code" : "Function '" + owner.replace('$', ':') + "'";
    return new BytecodeException(subject + " is too large for the bytecode target: " + reason);
  }

  /** Get the compiled bytecode as a byte array */
  public byte[] bytes() {
    return Arrays.copyOf(data, size);
  }

  /** Get size */
  public int size() {
    return size;
  }

  /** Append raw bytes from another chunk */
  public void append(final byte[] bytes) {
    ensure(bytes.length);
    System.arraycopy(bytes, 0, data, size, bytes.length);
    size += bytes.length;
  }

  private void ensure(final int additional) {
    if (size + additional > data.length) {
      data = Arrays.copyOf(data, Math.max(data.length * 2, size + additional));
    }
  }
}
