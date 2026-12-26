package io.safelang.runtime;

import io.safelang.ast.UniqueName;
import io.safelang.interpreter.InterpreterException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Runtime value in the SAFE language. Sealed over 14 kinds: int, uint, float, string, bool, void,
 * bytes, tuple, enum, function, set, list, map, and object.
 *
 * <p>All runtime errors raised by SAFEValue methods are {@link InterpreterException}s. Both the
 * interpreter and the bytecode VM catch them and wrap them in their backend-specific exception
 * types.
 *
 * <h2>Accessor aliasing rule</h2>
 *
 * <p>All {@code as*()} accessors return a <b>live reference</b> to the underlying storage — {@code
 * asList}, {@code asTuple}, {@code asSet}, {@code asMap}, {@code asBytes}, and {@code fields} are
 * uniform so callers do not need to remember which accessors clone and which don't.
 *
 * <p>Values never change after creation: a write goes through {@link #with} or {@link #write} and
 * produces a new value. Callers must therefore not modify what an accessor returns. The {@link
 * io.safelang.interpreter.builtins.BinaryBuiltins} {@code bset}/{@code bpatch} executors are the
 * canonical example of cloning at the call site first.
 */
public sealed interface SAFEValue
    permits SAFEValue.IntValue,
        SAFEValue.UintValue,
        SAFEValue.FloatValue,
        SAFEValue.StringValue,
        SAFEValue.BoolValue,
        SAFEValue.VoidValue,
        SAFEValue.BytesValue,
        SAFEValue.TupleValue,
        SAFEValue.EnumValue,
        SAFEValue.FunctionValue,
        SAFEValue.SetValue,
        SAFEValue.ListValue,
        SAFEValue.MapValue,
        SAFEValue.ObjectValue {

  int MAX_TUPLE_SIZE = 64;

  // Upper bound on a `while (cond) bound (N)` loop's declared iteration count. The bound makes a
  // while loop terminating, but an unbounded N (billions/trillions) still lets a guest burn the
  // host
  // CPU. This caps the declared bound so a single loop cannot request pathological work.
  long MAX_WHILE_BOUND = 1_000_000_000L;

  // ------------------------------------------------------------------
  // Factories
  // ------------------------------------------------------------------

  static SAFEValue ofInt(final long value) {
    return new IntValue(value);
  }

  static SAFEValue ofFloat(final double value) {
    return new FloatValue(value);
  }

  static SAFEValue ofUint(final long value) {
    if (value < 0) {
      throw new InterpreterException("Unsigned integer cannot be negative: " + value);
    }
    return new UintValue(value);
  }

  // Create uint from raw bits (no negativity check) for bitwise operations.
  // SAFE uint uses the non-negative long range [0, Long.MAX_VALUE].
  static SAFEValue ofUintRaw(final long bits) {
    return new UintValue(bits & Long.MAX_VALUE);
  }

  static SAFEValue ofString(final String value) {
    return new StringValue(value != null ? value : "");
  }

  /** {@code value} as a string. */
  static StringValue text(final SAFEValue value) {
    return value instanceof StringValue string ? string : new StringValue(value.asString());
  }

  static SAFEValue ofBoolean(final boolean value) {
    return new BoolValue(value);
  }

  static SAFEValue ofVoid() {
    return VoidValue.INSTANCE;
  }

  static SAFEValue ofList(final List<SAFEValue> list) {
    if (list == null) return new ListValue(PersistentList.empty());
    if (list instanceof PersistentList<SAFEValue> persistent) return new ListValue(persistent);
    return new ListValue(PersistentList.from(list));
  }

  static SAFEValue ofMap(final Map<SAFEValue, SAFEValue> map) {
    return new MapValue(PersistentMap.from(map));
  }

  static SAFEValue ofObject(final String type, final Map<String, SAFEValue> fields) {
    return new ObjectValue(type, new LinkedHashMap<>(fields));
  }

  static SAFEValue ofEnum(final String type, final String variant, final List<SAFEValue> data) {
    return new EnumValue(type, variant, data != null ? new ArrayList<>(data) : new ArrayList<>());
  }

  static SAFEValue ofTuple(final List<SAFEValue> elements) {
    final var source = elements != null ? elements : List.<SAFEValue>of();
    if (source.size() > MAX_TUPLE_SIZE) {
      throw new InterpreterException(
          "Tuple size " + source.size() + " exceeds maximum of " + MAX_TUPLE_SIZE);
    }
    return new TupleValue(new ArrayList<>(source));
  }

  static SAFEValue ofSet(final LinkedHashSet<SAFEValue> elements) {
    return new SetValue(elements != null ? new LinkedHashSet<>(elements) : new LinkedHashSet<>());
  }

  static SAFEValue ofFunction(final Closure closure) {
    return new FunctionValue(closure);
  }

  static SAFEValue ofBytes(final byte[] value) {
    return new BytesValue(value != null ? value.clone() : new byte[0]);
  }

  // ------------------------------------------------------------------
  // Tag
  // ------------------------------------------------------------------

  ValueType type();

  default boolean isInt() {
    return this instanceof IntValue;
  }

  default boolean isFloat() {
    return this instanceof FloatValue;
  }

  default boolean isUint() {
    return this instanceof UintValue;
  }

  default boolean isString() {
    return this instanceof StringValue;
  }

  default boolean isBoolean() {
    return this instanceof BoolValue;
  }

  default boolean isList() {
    return this instanceof ListValue;
  }

  default boolean isObject() {
    return this instanceof ObjectValue;
  }

  default boolean isVoid() {
    return this instanceof VoidValue;
  }

  default boolean isMap() {
    return this instanceof MapValue;
  }

  default boolean isEnum() {
    return this instanceof EnumValue;
  }

  default boolean isTuple() {
    return this instanceof TupleValue;
  }

  default boolean isSet() {
    return this instanceof SetValue;
  }

  default boolean isFunction() {
    return this instanceof FunctionValue;
  }

  default boolean isBytes() {
    return this instanceof BytesValue;
  }

  default boolean isNumeric() {
    return this instanceof IntValue || this instanceof FloatValue || this instanceof UintValue;
  }

  // ------------------------------------------------------------------
  // Accessors — default implementations throw; each subtype overrides the
  // accessors that make sense for it plus any coercions (e.g. INT.asFloat).
  // ------------------------------------------------------------------

  default long asInt() {
    throw new InterpreterException("Cannot convert " + type() + " to int");
  }

  /**
   * This integer as a Java index or size. A value beyond 32 bits clamps, so it stays out of range
   * instead of wrapping to a valid position.
   */
  default int asIndex() {
    return (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, asInt()));
  }

  default double asFloat() {
    throw new InterpreterException("Cannot convert " + type() + " to float");
  }

  default long asUint() {
    throw new InterpreterException("Cannot convert " + type() + " to uint");
  }

  default boolean asBoolean() {
    return false;
  }

  default String asString() {
    return "";
  }

  default List<SAFEValue> asList() {
    throw new InterpreterException("Cannot convert " + type() + " to list");
  }

  default PersistentList<SAFEValue> asPersistentList() {
    throw new InterpreterException("Cannot convert " + type() + " to list");
  }

  default Map<SAFEValue, SAFEValue> asMap() {
    throw new InterpreterException("Cannot convert " + type() + " to map");
  }

  default LinkedHashSet<SAFEValue> asSet() {
    throw new InterpreterException("Cannot convert " + type() + " to set");
  }

  default List<SAFEValue> asTuple() {
    throw new InterpreterException("Cannot convert " + type() + " to tuple");
  }

  default int tupleSize() {
    return asTuple().size();
  }

  default Closure asClosure() {
    throw new InterpreterException("Cannot convert " + type() + " to function");
  }

  default byte[] asBytes() {
    throw new InterpreterException("Expected bytes, got " + type());
  }

  default Map<String, SAFEValue> fields() {
    throw new InterpreterException("Cannot convert " + type() + " to object");
  }

  default String enumType() {
    throw new InterpreterException("Cannot get enum type name from " + type());
  }

  default String variant() {
    throw new InterpreterException("Cannot get enum variant from " + type());
  }

  default List<SAFEValue> data() {
    throw new InterpreterException("Cannot get enum data from " + type());
  }

  default SAFEValue element(final long index) {
    final var list = asList();
    if (index < 0 || index >= list.size()) {
      throw new InterpreterException("List index out of bounds: " + index);
    }
    return list.get((int) index);
  }

  default SAFEValue entry(final SAFEValue key) {
    final var result = asMap().get(key);
    if (result == null) throw new InterpreterException("Key not found in map");
    return result;
  }

  /** The element of {@code container} at {@code key}. */
  static SAFEValue index(final SAFEValue container, final SAFEValue key) {
    return switch (container) {
      case ListValue list -> list.element(key.asInt());
      case TupleValue(List<SAFEValue> elements) -> {
        final var position = key.asInt();
        if (position < 0 || position >= elements.size()) {
          throw new InterpreterException("Tuple index out of bounds: " + position);
        }
        yield elements.get((int) position);
      }
      case MapValue map -> map.entry(key);
      case StringValue text -> {
        final var position = key.asInt();
        if (position < 0 || position >= text.size()) {
          throw new InterpreterException("String index out of bounds: " + position);
        }
        yield text.part((int) position, (int) position + 1);
      }
      default -> throw new InterpreterException("Cannot index into " + container.type());
    };
  }

  /**
   * Returns this value with the part named by {@code key} replaced: an index of a list, a key of a
   * map, or the name of a struct field. The receiver is unchanged.
   */
  default SAFEValue with(final SAFEValue key, final SAFEValue value) {
    throw new InterpreterException("Cannot index into " + type());
  }

  /**
   * Returns {@code root} with the part at {@code path} replaced, rebuilding every level above it.
   * Each step of the path is a key as described in {@link #with}.
   */
  static SAFEValue write(final SAFEValue root, final List<SAFEValue> path, final SAFEValue value) {
    final var key = path.getFirst();
    if (path.size() == 1) return root.with(key, value);
    final var child =
        switch (root) {
          case ListValue list -> list.element(key.asInt());
          case MapValue map -> map.entry(key);
          case ObjectValue object -> object.field(key.asString());
          default -> throw new InterpreterException("Cannot index into " + root.type());
        };
    return root.with(key, write(child, path.subList(1, path.size()), value));
  }

  // ------------------------------------------------------------------
  // Arithmetic / bitwise / compare — static; preserved verbatim from the
  // previous implementation.
  // ------------------------------------------------------------------

  static SAFEValue add(final SAFEValue left, final SAFEValue right) {
    if (left.isBytes() && right.isBytes()) {
      final var a = left.asBytes();
      final var b = right.asBytes();
      Size.check("bytes", (long) a.length + b.length);
      final var result = new byte[a.length + b.length];
      System.arraycopy(a, 0, result, 0, a.length);
      System.arraycopy(b, 0, result, a.length, b.length);
      return new BytesValue(result);
    }
    if (left.isString() || right.isString()) {
      final var first = left.asString();
      final var second = right.asString();
      Size.check("string", (long) first.length() + second.length());
      return text(left).join(text(right), first + second);
    }
    if (left.isFloat() || right.isFloat()) {
      return ofFloat(left.asFloat() + right.asFloat());
    }
    if (left.isInt() && right.isInt()) {
      try {
        return ofInt(Math.addExact(left.asInt(), right.asInt()));
      } catch (ArithmeticException e) {
        throw new InterpreterException("Integer overflow");
      }
    }
    if (left.isUint() || right.isUint()) {
      final long result = left.asUint() + right.asUint();
      if (result < 0) {
        throw new InterpreterException("Unsigned integer overflow");
      }
      return ofUint(result);
    }
    throw new InterpreterException("Cannot add " + left.type() + " and " + right.type());
  }

  static SAFEValue subtract(final SAFEValue left, final SAFEValue right) {
    if (left.isFloat() || right.isFloat()) {
      return ofFloat(left.asFloat() - right.asFloat());
    }
    if (left.isInt() && right.isInt()) {
      try {
        return ofInt(Math.subtractExact(left.asInt(), right.asInt()));
      } catch (ArithmeticException e) {
        throw new InterpreterException("Integer overflow");
      }
    }
    if (left.isUint() || right.isUint()) {
      if (Long.compareUnsigned(left.asUint(), right.asUint()) < 0) {
        throw new InterpreterException("Unsigned integer underflow");
      }
      return ofUint(left.asUint() - right.asUint());
    }
    throw new InterpreterException("Cannot subtract " + left.type() + " and " + right.type());
  }

  static SAFEValue multiply(final SAFEValue left, final SAFEValue right) {
    if (left.isFloat() || right.isFloat()) {
      return ofFloat(left.asFloat() * right.asFloat());
    }
    if (left.isInt() && right.isInt()) {
      try {
        return ofInt(Math.multiplyExact(left.asInt(), right.asInt()));
      } catch (ArithmeticException e) {
        throw new InterpreterException("Integer overflow");
      }
    }
    if (left.isUint() || right.isUint()) {
      final long a = left.asUint();
      final long b = right.asUint();
      final long result = a * b;
      if (result < 0 || Math.multiplyHigh(a, b) != 0) {
        throw new InterpreterException("Unsigned integer overflow");
      }
      return ofUint(result);
    }
    throw new InterpreterException("Cannot multiply " + left.type() + " and " + right.type());
  }

  static SAFEValue divide(final SAFEValue left, final SAFEValue right) {
    if (left.isFloat() || right.isFloat()) {
      final var divisor = right.asFloat();
      if (divisor == 0.0) throw new InterpreterException("Division by zero");
      return ofFloat(left.asFloat() / divisor);
    }
    if (left.isInt() && right.isInt()) {
      final var divisor = right.asInt();
      if (divisor == 0) throw new InterpreterException("Division by zero");
      if (left.asInt() == Long.MIN_VALUE && divisor == -1) {
        throw new InterpreterException("Integer overflow: INT64_MIN / -1");
      }
      return ofInt(left.asInt() / divisor);
    }
    if (left.isUint() || right.isUint()) {
      final var divisor = right.asUint();
      if (divisor == 0) throw new InterpreterException("Division by zero");
      return ofUint(left.asUint() / divisor);
    }
    throw new InterpreterException("Cannot divide " + left.type() + " and " + right.type());
  }

  static SAFEValue modulo(final SAFEValue left, final SAFEValue right) {
    if (left.isInt() && right.isInt()) {
      final var divisor = right.asInt();
      if (divisor == 0) throw new InterpreterException("Division by zero");
      return ofInt(left.asInt() % divisor);
    }
    if (left.isUint() || right.isUint()) {
      final var divisor = right.asUint();
      if (divisor == 0) throw new InterpreterException("Division by zero");
      return ofUint(left.asUint() % divisor);
    }
    throw new InterpreterException("Cannot modulo " + left.type() + " and " + right.type());
  }

  static int compare(final SAFEValue left, final SAFEValue right) {
    if (left.isBytes() && right.isBytes()) {
      return Arrays.compareUnsigned(left.asBytes(), right.asBytes());
    }
    if (!left.isNumeric() || !right.isNumeric()) {
      throw new InterpreterException("Comparison requires numeric types");
    }
    if (left.isFloat() || right.isFloat()) {
      // Zeros are equal, and NaN equals NaN and is above all others.
      return Double.compare(left.asFloat() + 0.0, right.asFloat() + 0.0);
    }
    return Long.compare(left.asInt(), right.asInt());
  }

  static SAFEValue negate(final SAFEValue operand) {
    return switch (operand) {
      case IntValue(long v) -> {
        try {
          yield ofInt(Math.negateExact(v));
        } catch (ArithmeticException e) {
          throw new InterpreterException("Integer overflow");
        }
      }
      case FloatValue(double v) -> ofFloat(-v);
      case UintValue(long v) -> {
        if (v == 0) yield ofUint(0);
        throw new InterpreterException("Cannot negate unsigned integer (would be negative)");
      }
      default -> throw new InterpreterException("Cannot negate " + operand.type());
    };
  }

  static SAFEValue bitwiseAnd(final SAFEValue left, final SAFEValue right) {
    if (left.isUint() || right.isUint()) return ofUint(left.asUint() & right.asUint());
    if (left.isInt() && right.isInt()) return ofInt(left.asInt() & right.asInt());
    throw new InterpreterException("Bitwise AND requires int or uint types");
  }

  static SAFEValue bitwiseOr(final SAFEValue left, final SAFEValue right) {
    if (left.isUint() || right.isUint()) return ofUintRaw(left.asUint() | right.asUint());
    if (left.isInt() && right.isInt()) return ofInt(left.asInt() | right.asInt());
    throw new InterpreterException("Bitwise OR requires int or uint types");
  }

  static SAFEValue bitwiseXor(final SAFEValue left, final SAFEValue right) {
    if (left.isUint() || right.isUint()) return ofUintRaw(left.asUint() ^ right.asUint());
    if (left.isInt() && right.isInt()) return ofInt(left.asInt() ^ right.asInt());
    throw new InterpreterException("Bitwise XOR requires int or uint types");
  }

  static SAFEValue bitwiseNot(final SAFEValue operand) {
    return switch (operand) {
      case UintValue(long v) -> ofUintRaw(~v);
      case IntValue(long v) -> ofInt(~v);
      default -> throw new InterpreterException("Bitwise NOT requires int or uint type");
    };
  }

  static SAFEValue shiftLeft(final SAFEValue left, final SAFEValue right) {
    final var amount = shiftAmount(right);
    if (left.isUint() || right.isUint()) return ofUintRaw(left.asUint() << amount);
    if (left.isInt() && right.isInt()) return ofInt(left.asInt() << amount);
    throw new InterpreterException("Left shift requires int or uint types");
  }

  static SAFEValue shiftRight(final SAFEValue left, final SAFEValue right) {
    final var amount = shiftAmount(right);
    if (left.isUint() || right.isUint()) return ofUintRaw(left.asUint() >>> amount);
    if (left.isInt() && right.isInt()) return ofInt(left.asInt() >> amount);
    throw new InterpreterException("Right shift requires int or uint types");
  }

  // Validate the shift amount on the full 64-bit value, before any cast.
  // Casting first would silently truncate the high bits — a uint amount of
  // (2^32 + 32) would survive the bounds check after truncation to 32.
  private static int shiftAmount(final SAFEValue value) {
    final var raw = value.isUint() ? value.asUint() : value.asInt();
    if (raw < 0 || raw > 63) {
      throw new InterpreterException("Shift amount must be 0-63, got " + raw);
    }
    return (int) raw;
  }

  private static String join(
      final Iterable<SAFEValue> items, final String open, final String close) {
    final var builder = new Text().append(open);
    var first = true;
    for (final var item : items) {
      if (!first) builder.append(", ");
      builder.append(item.asString());
      first = false;
    }
    return builder.append(close).toString();
  }

  // ------------------------------------------------------------------
  // Variants
  // ------------------------------------------------------------------

  record IntValue(long value) implements SAFEValue {
    @Override
    public ValueType type() {
      return ValueType.INT;
    }

    @Override
    public long asInt() {
      return value;
    }

    @Override
    public double asFloat() {
      return value;
    }

    @Override
    public long asUint() {
      if (value < 0) {
        throw new InterpreterException("Cannot convert negative int to uint: " + value);
      }
      return value;
    }

    @Override
    public boolean asBoolean() {
      return value != 0;
    }

    @Override
    public String asString() {
      return Long.toString(value);
    }

    @Override
    public String toString() {
      return asString();
    }
  }

  record UintValue(long value) implements SAFEValue {
    @Override
    public ValueType type() {
      return ValueType.UINT;
    }

    @Override
    public long asInt() {
      return value;
    }

    @Override
    public double asFloat() {
      return value;
    }

    @Override
    public long asUint() {
      return value;
    }

    @Override
    public boolean asBoolean() {
      return value != 0;
    }

    @Override
    public String asString() {
      return Long.toString(value);
    }

    @Override
    public String toString() {
      return asString();
    }
  }

  record FloatValue(double value) implements SAFEValue {
    @Override
    public ValueType type() {
      return ValueType.FLOAT;
    }

    @Override
    public long asInt() {
      return (long) value;
    }

    @Override
    public double asFloat() {
      return value;
    }

    @Override
    public long asUint() {
      final long result = (long) value;
      if (result < 0) {
        throw new InterpreterException("Cannot convert negative float to uint");
      }
      return result;
    }

    @Override
    public boolean asBoolean() {
      return value != 0.0;
    }

    @Override
    public String asString() {
      return Double.toString(value);
    }

    @Override
    public String toString() {
      return asString();
    }

    @Override
    public boolean equals(final Object other) {
      if (!(other instanceof FloatValue that)) return false;
      var a = value;
      var b = that.value;
      if (a == 0.0) a = 0.0;
      if (b == 0.0) b = 0.0;
      return Double.compare(a, b) == 0;
    }

    @Override
    public int hashCode() {
      var d = value;
      if (d == 0.0) d = 0.0; // canonicalize -0.0 → +0.0
      if (Double.isNaN(d)) d = Double.NaN; // canonicalize all NaN bit patterns
      return Objects.hash(ValueType.FLOAT, Double.hashCode(d));
    }
  }

  /**
   * A string, whose characters are code points. It is a class because it remembers, once somebody
   * asks, where its characters are.
   */
  final class StringValue implements SAFEValue {

    /** The code points, or null if each {@code char} is one. */
    private record Points(int[] values) {}

    private static final Points PLAIN = new Points(null);

    private final String value;
    private Points points;

    StringValue(final String value) {
      Size.check(value);
      this.value = value;
    }

    public String value() {
      return value;
    }

    private Points points() {
      if (points == null) {
        points =
            value.codePointCount(0, value.length()) == value.length()
                ? PLAIN
                : new Points(value.codePoints().toArray());
      }
      return points;
    }

    /** The number of characters. */
    public int size() {
      final var values = points().values();
      return values == null ? value.length() : values.length;
    }

    /** The characters from {@code start} up to {@code end}. */
    public StringValue part(final int start, final int end) {
      final var values = points().values();
      return new StringValue(
          values == null ? value.substring(start, end) : new String(values, start, end - start));
    }

    public List<SAFEValue> characters() {
      final var result = new ArrayList<SAFEValue>(value.length());
      value.codePoints().forEach(point -> result.add(new StringValue(Character.toString(point))));
      return result;
    }

    /** The character where {@code part} starts, or -1. */
    public int find(final String part) {
      final var found = value.indexOf(part);
      return found < 0 || points() == PLAIN ? found : value.codePointCount(0, found);
    }

    /** {@code whole}, which is this string and {@code next}, and as plain as both. */
    private StringValue join(final StringValue next, final String whole) {
      final var result = new StringValue(whole);
      if (points == PLAIN && (next.points == PLAIN || next.value.length() < 32)) {
        if (next.points() == PLAIN) result.points = PLAIN;
      }
      return result;
    }

    @Override
    public boolean equals(final Object other) {
      return other instanceof StringValue string && value.equals(string.value);
    }

    @Override
    public int hashCode() {
      return value.hashCode();
    }

    @Override
    public ValueType type() {
      return ValueType.STRING;
    }

    @Override
    public long asInt() {
      return whole("int");
    }

    @Override
    public double asFloat() {
      final var text = value.trim();
      // Java also reads "1.5f", "1.5d" and "0x1p3".
      final var last = text.isEmpty() ? ' ' : text.charAt(text.length() - 1);
      if ("fFdD".indexOf(last) >= 0 || text.indexOf('x') >= 0 || text.indexOf('X') >= 0) {
        throw unreadable("float");
      }
      try {
        return Double.parseDouble(text);
      } catch (NumberFormatException e) {
        throw unreadable("float");
      }
    }

    @Override
    public long asUint() {
      final var result = whole("uint");
      if (result < 0) {
        throw new InterpreterException("Cannot convert negative number to uint: " + result);
      }
      return result;
    }

    private long whole(final String type) {
      // Java also reads the digits of other scripts.
      if (value.chars().anyMatch(letter -> letter > '9')) throw unreadable(type);
      try {
        return Long.parseLong(value);
      } catch (NumberFormatException e) {
        throw unreadable(type);
      }
    }

    private InterpreterException unreadable(final String type) {
      return new InterpreterException("Cannot convert string '" + value + "' to " + type);
    }

    @Override
    public boolean asBoolean() {
      return !value.isEmpty();
    }

    @Override
    public String asString() {
      return value;
    }

    @Override
    public String toString() {
      return value;
    }
  }

  record BoolValue(boolean value) implements SAFEValue {
    @Override
    public ValueType type() {
      return ValueType.BOOLEAN;
    }

    @Override
    public long asInt() {
      return value ? 1 : 0;
    }

    @Override
    public double asFloat() {
      return value ? 1.0 : 0.0;
    }

    @Override
    public long asUint() {
      return value ? 1 : 0;
    }

    @Override
    public boolean asBoolean() {
      return value;
    }

    @Override
    public String asString() {
      return Boolean.toString(value);
    }

    @Override
    public String toString() {
      return asString();
    }
  }

  record VoidValue() implements SAFEValue {
    static final VoidValue INSTANCE = new VoidValue();

    @Override
    public ValueType type() {
      return ValueType.VOID;
    }

    @Override
    public boolean asBoolean() {
      return false;
    }

    @Override
    public String asString() {
      return "void";
    }

    @Override
    public String toString() {
      return "void";
    }
  }

  record BytesValue(byte[] value) implements SAFEValue {
    public BytesValue {
      Size.check("bytes", value.length);
    }

    @Override
    public ValueType type() {
      return ValueType.BYTES;
    }

    @Override
    public byte[] asBytes() {
      return value;
    }

    @Override
    public boolean asBoolean() {
      return value.length > 0;
    }

    @Override
    public String asString() {
      Size.check("string", value.length * 2L);
      final var builder = new StringBuilder(value.length * 2);
      for (final var b : value) {
        builder.append(String.format("%02x", b & 0xFF));
      }
      return builder.toString();
    }

    @Override
    public String toString() {
      return asString();
    }

    @Override
    public boolean equals(final Object other) {
      return other instanceof BytesValue that && Arrays.equals(value, that.value);
    }

    @Override
    public int hashCode() {
      return Objects.hash(ValueType.BYTES, Arrays.hashCode(value));
    }
  }

  record TupleValue(List<SAFEValue> value) implements SAFEValue {
    @Override
    public ValueType type() {
      return ValueType.TUPLE;
    }

    @Override
    public List<SAFEValue> asTuple() {
      return value;
    }

    @Override
    public boolean asBoolean() {
      return !value.isEmpty();
    }

    @Override
    public String asString() {
      return join(value, "(", ")");
    }

    @Override
    public String toString() {
      return asString();
    }
  }

  record SetValue(LinkedHashSet<SAFEValue> value) implements SAFEValue {
    @Override
    public ValueType type() {
      return ValueType.SET;
    }

    @Override
    public LinkedHashSet<SAFEValue> asSet() {
      return value;
    }

    @Override
    public boolean asBoolean() {
      return !value.isEmpty();
    }

    @Override
    public String asString() {
      return join(value, "#{", "}");
    }

    @Override
    public String toString() {
      return asString();
    }
  }

  record EnumValue(String enumType, String variant, List<SAFEValue> data) implements SAFEValue {
    @Override
    public ValueType type() {
      return ValueType.ENUM;
    }

    @Override
    public boolean asBoolean() {
      return true;
    }

    @Override
    public String asString() {
      final var builder = new Text().append(UniqueName.show(enumType)).append(".").append(variant);
      if (!data.isEmpty()) {
        builder.append(join(data, "(", ")"));
      }
      return builder.toString();
    }

    @Override
    public List<SAFEValue> data() {
      return new ArrayList<>(data);
    }

    @Override
    public String toString() {
      return asString();
    }
  }

  record FunctionValue(Closure closure) implements SAFEValue {
    @Override
    public ValueType type() {
      return ValueType.FUNCTION;
    }

    @Override
    public Closure asClosure() {
      return closure;
    }

    @Override
    public boolean asBoolean() {
      return true;
    }

    @Override
    public String asString() {
      return "fn";
    }

    @Override
    public String toString() {
      return asString();
    }

    @Override
    public boolean equals(final Object other) {
      // Closures compare by identity — two distinct closures are never equal
      // even if their ASTs match, to match the pre-refactor semantics.
      return other instanceof FunctionValue that && closure == that.closure;
    }

    @Override
    public int hashCode() {
      return System.identityHashCode(closure);
    }
  }

  // ------------------------------------------------------------------
  // Collections: a write returns a new value that shares structure
  // ------------------------------------------------------------------

  final class ListValue implements SAFEValue {
    private final PersistentList<SAFEValue> list;

    ListValue(final PersistentList<SAFEValue> list) {
      this.list = list;
    }

    @Override
    public ValueType type() {
      return ValueType.LIST;
    }

    @Override
    public List<SAFEValue> asList() {
      return list;
    }

    @Override
    public PersistentList<SAFEValue> asPersistentList() {
      return list;
    }

    @Override
    public boolean asBoolean() {
      return !list.isEmpty();
    }

    @Override
    public String asString() {
      return join(list, "[", "]");
    }

    @Override
    public SAFEValue element(final long index) {
      if (index < 0 || index >= list.size()) {
        throw new InterpreterException("List index out of bounds: " + index);
      }
      return list.get((int) index);
    }

    @Override
    public SAFEValue with(final SAFEValue key, final SAFEValue value) {
      final var index = key.asInt();
      if (index < 0 || index >= list.size()) {
        throw new InterpreterException("List index out of bounds: " + index);
      }
      return new ListValue(list.update((int) index, value));
    }

    @Override
    public String toString() {
      return asString();
    }

    @Override
    public boolean equals(final Object other) {
      return other instanceof ListValue that && list.equals(that.list);
    }

    @Override
    public int hashCode() {
      return Objects.hash(ValueType.LIST, list);
    }
  }

  final class MapValue implements SAFEValue {
    private final PersistentMap map;

    MapValue(final Map<SAFEValue, SAFEValue> map) {
      this.map = map instanceof PersistentMap persistent ? persistent : PersistentMap.from(map);
    }

    @Override
    public ValueType type() {
      return ValueType.MAP;
    }

    @Override
    public Map<SAFEValue, SAFEValue> asMap() {
      return map;
    }

    @Override
    public boolean asBoolean() {
      return !map.isEmpty();
    }

    @Override
    public String asString() {
      final var builder = new Text().append("{");
      var first = true;
      for (final var e : map.entrySet()) {
        if (!first) builder.append(", ");
        builder.append(e.getKey().asString()).append(": ").append(e.getValue().asString());
        first = false;
      }
      return builder.append("}").toString();
    }

    @Override
    public SAFEValue entry(final SAFEValue key) {
      final var result = map.get(key);
      if (result == null) throw new InterpreterException("Key not found in map");
      return result;
    }

    @Override
    public SAFEValue with(final SAFEValue key, final SAFEValue value) {
      return new MapValue(map.with(key, value));
    }

    @Override
    public String toString() {
      return asString();
    }

    @Override
    public boolean equals(final Object other) {
      return other instanceof MapValue that && map.equals(that.map);
    }

    @Override
    public int hashCode() {
      return Objects.hash(ValueType.MAP, map);
    }
  }

  final class ObjectValue implements SAFEValue {
    private final String typeName;
    private final Map<String, SAFEValue> fields;

    ObjectValue(final String typeName, final Map<String, SAFEValue> fields) {
      this.typeName = typeName;
      this.fields = fields;
    }

    @Override
    public ValueType type() {
      return ValueType.OBJECT;
    }

    String typeName() {
      return typeName;
    }

    @Override
    public Map<String, SAFEValue> fields() {
      return fields;
    }

    @Override
    public boolean asBoolean() {
      return true;
    }

    @Override
    public String asString() {
      final var builder = new Text().append(UniqueName.show(typeName)).append(" { ");
      var first = true;
      for (final var entry : fields.entrySet()) {
        if (!first) builder.append(", ");
        builder.append(entry.getKey()).append(": ").append(entry.getValue().asString());
        first = false;
      }
      return builder.append(" }").toString();
    }

    private SAFEValue field(final String name) {
      final var value = fields.get(name);
      if (value == null) throw new InterpreterException("Field not found: " + name);
      return value;
    }

    @Override
    public SAFEValue with(final SAFEValue key, final SAFEValue value) {
      final var updated = new LinkedHashMap<>(fields);
      updated.put(key.asString(), value);
      return new ObjectValue(typeName, updated);
    }

    @Override
    public String toString() {
      return asString();
    }

    @Override
    public boolean equals(final Object other) {
      return other instanceof ObjectValue that
          && typeName.equals(that.typeName)
          && fields.equals(that.fields);
    }

    @Override
    public int hashCode() {
      return Objects.hash(ValueType.OBJECT, typeName, fields);
    }
  }

  enum ValueType {
    INT,
    FLOAT,
    UINT,
    STRING,
    BOOLEAN,
    LIST,
    OBJECT,
    VOID,
    MAP,
    ENUM,
    TUPLE,
    SET,
    FUNCTION,
    BYTES
  }
}
