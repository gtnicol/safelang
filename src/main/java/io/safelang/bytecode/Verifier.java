package io.safelang.bytecode;

import io.safelang.runtime.BuiltinRegistry;
import io.safelang.runtime.Capabilities;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Checks a module from a file or from assembly text before its first instruction runs, so that the
 * VM can rely on it: every operand is valid, every jump ends at an instruction, every loop is
 * bounded, and the stack has the same number of values on every path.
 *
 * <p>Loops are bounded because a jump back must end at an {@code iter_next}, which uses up one
 * round each time and leaves the loop after the last one. Nothing inside the loop may start its
 * iterator again, and loops are nested or separate.
 */
final class Verifier {

  /** What an instruction takes from the stack and puts on it. */
  private record Effect(int pops, int pushes) {}

  private record Loop(int start, int end) {
    boolean holds(final int position) {
      return start <= position && position <= end;
    }
  }

  private enum Kind {
    MAIN,
    FUNCTION,
    CONTRACT
  }

  private final BytecodeModule module;
  private final Map<String, FunctionDefinition> functions = new HashMap<>();
  private final Set<String> declared = new HashSet<>();
  private final Set<String> readable = new HashSet<>();

  private Verifier(final BytecodeModule module) {
    this.module = module;
  }

  /** Throws if the module breaks a rule. */
  static void verify(final BytecodeModule module) {
    new Verifier(module).run();
  }

  private void run() {
    for (final var function : module.functions()) {
      if (functions.put(function.name(), function) != null) {
        throw twice("function", function.name());
      }
    }
    for (final var global : module.globals()) {
      if (!declared.add(global.name())) throw twice("global", global.name());
    }
    readable.addAll(declared);
    readable.addAll(BuiltinRegistry.variables(Capabilities.all()).keySet());
    for (final var type : module.types()) {
      unique("field", type.fields().stream().map(TypeDefinition.FieldInfo::name).toList());
    }
    for (final var enumeration : module.enums()) {
      unique("variant", enumeration.variants().stream().map(EnumInfo.VariantInfo::name).toList());
      for (final var variant : enumeration.variants()) {
        if (!variant.hasFields()) readable.add(variant.name());
      }
    }
    slots(null, 0, module.locals());
    new Block(null, Kind.MAIN, module.main(), module.locals()).check();
    module.functions().forEach(this::check);
  }

  private void check(final FunctionDefinition function) {
    final var name = function.name();
    if (function.parameters() > 0xFF) {
      throw invalid(name, null, function.parameters() + " parameters are more than 255");
    }
    // The VM stores the result for the contract in the slot after the parameters.
    final var needed = function.parameters() + (function.hasEnsures() ? 1 : 0);
    slots(name, needed, function.locals());
    final var body = function.bytecode() != null ? function.bytecode() : new byte[0];
    new Block(name, Kind.FUNCTION, body, function.locals()).check();
    for (final var contract :
        Arrays.asList(function.requires(), function.ensures(), function.decreases())) {
      if (contract != null) {
        new Block(name, Kind.CONTRACT, contract, function.locals()).check();
      }
    }
  }

  private static void slots(final String owner, final int needed, final int count) {
    if (count < needed || count > BytecodeModule.MAX_LOCALS) {
      final var range = "between " + needed + " and " + BytecodeModule.MAX_LOCALS;
      throw invalid(owner, null, count + " local slots, but the number must be " + range);
    }
  }

  private static void unique(final String kind, final Collection<String> names) {
    final var seen = new HashSet<String>();
    for (final var name : names) {
      if (!seen.add(name)) throw twice(kind, name);
    }
  }

  private static BytecodeException twice(final String kind, final String name) {
    return new BytecodeException("Invalid bytecode: " + kind + " '" + name + "' is there twice");
  }

  private static BytecodeException invalid(
      final String owner, final Integer position, final String reason) {
    final var place = owner == null ? "the main code" : "'" + owner.replace('$', ':') + "'";
    final var address = position == null ? "" : " at " + position;
    return new BytecodeException("Invalid bytecode in " + place + address + ": " + reason);
  }

  private static String count(final int number, final String noun) {
    return number + " " + noun + (number == 1 ? "" : "s");
  }

  /** The code of one function, contract or of the program. */
  private final class Block {

    private static final int UNSEEN = -1;

    private final String owner;
    private final Kind kind;
    private final byte[] code;
    private final int locals;
    private final BitSet starts = new BitSet();
    private final int[] depths; // values on the stack before each instruction
    private final Deque<Integer> pending = new ArrayDeque<>();
    private final Map<Integer, Integer> loops = new HashMap<>(); // start to the last jump back
    private final Map<Integer, TreeSet<Integer>> iterators =
        new HashMap<>(); // slot to the positions of iter_init
    private int position;

    Block(final String owner, final Kind kind, final byte[] code, final int locals) {
      this.owner = owner;
      this.kind = kind;
      this.code = code;
      this.locals = locals;
      this.depths = new int[code.length + 1];
      Arrays.fill(depths, UNSEEN);
    }

    void check() {
      decode();
      operands();
      depths[0] = 0;
      pending.add(0);
      while (!pending.isEmpty()) {
        position = pending.poll();
        if (position == code.length) end();
        else step();
      }
    }

    private void decode() {
      while (position < code.length) {
        starts.set(position);
        final var value = code[position] & 0xFF;
        if (!OpCode.exists(value)) throw fail("unknown opcode 0x" + Integer.toHexString(value));
        final var size = OpCode.fromCode(value).getInstructionSize();
        if (size > code.length - position) throw fail("the instruction is cut off");
        position += size;
      }
      starts.set(code.length);
    }

    /** Checks all code, also what cannot be reached, because other tools read it too. */
    private void operands() {
      for (position = 0; position < code.length; position = starts.nextSetBit(position + 1)) {
        final var instruction = instruction();
        effect(instruction);
        if (instruction == OpCode.ITER_INIT) {
          iterators.computeIfAbsent(operand(1), slot -> new TreeSet<>()).add(position);
        }
        final var distance = distance(instruction);
        if (distance > 0) target(instruction, distance);
      }
      nesting();
    }

    private OpCode instruction() {
      return OpCode.fromCode(code[position] & 0xFF);
    }

    /**
     * Where the offset of a jump is in its instruction, or 0 for an instruction that is no jump.
     */
    private static int distance(final OpCode instruction) {
      return switch (instruction) {
        case JUMP, JUMP_FALSE, JUMP_TRUE -> 1;
        case ITER_NEXT -> 3;
        case MATCH_ENUM -> 5;
        default -> 0;
      };
    }

    private int destination(final OpCode instruction, final int distance) {
      return position + instruction.getInstructionSize() + (short) operand(distance);
    }

    private void target(final OpCode instruction, final int distance) {
      final var target = destination(instruction, distance);
      if (target < 0 || target > code.length) throw fail("a jump out of the code");
      if (!starts.get(target)) throw fail("a jump into an instruction");
      if (target > position) return;
      if (instruction != OpCode.JUMP || (code[target] & 0xFF) != OpCode.ITER_NEXT.code()) {
        throw fail("a jump back that is not a loop");
      }
      loops.merge(target, position, Math::max);
    }

    private void end() {
      if (kind == Kind.MAIN) throw fail("the code ends without 'halt'");
      if (kind == Kind.FUNCTION) throw fail("the code ends without 'return'");
      if (depths[position] != 1) throw fail("a contract must end with exactly 1 value");
    }

    private void step() {
      final var instruction = instruction();
      final var next = position + instruction.getInstructionSize();
      final var effect = effect(instruction);
      final var depth = depths[position];
      if (depth < effect.pops()) {
        final var needed = count(effect.pops(), "value");
        throw fail(
            "'" + instruction.mnemonic() + "' needs " + needed + " but the stack has " + depth);
      }
      final var rest = depth - effect.pops() + effect.pushes();
      switch (instruction) {
        case HALT -> {
          only(Kind.MAIN, instruction);
          if (depth != 0) throw fail("the program must end with an empty stack");
        }
        case RETURN -> {
          only(Kind.FUNCTION, instruction);
          if (depth != 1) throw fail("'return' needs exactly 1 value but the stack has " + depth);
        }
        case JUMP -> flow(destination(instruction, 1), rest);
        case JUMP_FALSE, JUMP_TRUE, MATCH_ENUM, ITER_NEXT -> {
          flow(destination(instruction, distance(instruction)), rest);
          flow(next, rest);
        }
        default -> flow(next, rest);
      }
    }

    private void only(final Kind allowed, final OpCode instruction) {
      if (kind != allowed) throw fail("'" + instruction.mnemonic() + "' is not allowed here");
    }

    private void flow(final int target, final int depth) {
      if (depths[target] == UNSEEN) {
        depths[target] = depth;
        pending.add(target);
      } else if (depths[target] != depth) {
        throw fail("a different number of values on the stack than on another way to " + target);
      }
    }

    /**
     * Loops are nested or separate. A loop ends behind itself, and does not hold the {@code
     * iter_init} of its own iterator.
     */
    private void nesting() {
      final var open = new ArrayDeque<Loop>();
      for (final var start : loops.keySet().stream().sorted().toList()) {
        final var loop = new Loop(start, loops.get(start));
        while (!open.isEmpty() && open.peek().end() < start) open.pop();
        position = start;
        if (!open.isEmpty() && open.peek().end() < loop.end()) throw fail("loops overlap");
        open.push(loop);
        if (loop.holds(destination(OpCode.ITER_NEXT, 3))) {
          throw fail("the end of a loop is inside the loop");
        }
        final var own = iterators.get(operand(1) - 1);
        final var again = own == null ? null : own.ceiling(start); // the first one after the start
        if (again != null && loop.holds(again)) {
          position = again;
          throw fail("a loop starts again inside itself");
        }
      }
    }

    /** Checks the operands of the instruction. */
    private Effect effect(final OpCode instruction) {
      return switch (instruction) {
        case CONST_INT, CONST_UINT -> {
          constant(ConstantPool.IntEntry.class, "an integer");
          yield new Effect(0, 1);
        }
        case CONST_FLOAT -> {
          constant(ConstantPool.FloatEntry.class, "a float");
          yield new Effect(0, 1);
        }
        case CONST_STR -> {
          text();
          yield new Effect(0, 1);
        }
        case PUSH_TRUE, PUSH_FALSE, PUSH_VOID -> new Effect(0, 1);
        case NOP, JUMP, HALT -> new Effect(0, 0);
        case POP, JUMP_FALSE, JUMP_TRUE, RETURN -> new Effect(1, 0);
        case MATCH_ENUM -> {
          variants();
          yield new Effect(1, 0);
        }
        case DUP -> new Effect(1, 2);
        case LOAD_LOCAL -> {
          slot(operand(1));
          yield new Effect(0, 1);
        }
        case STORE_LOCAL -> {
          slot(operand(1));
          yield new Effect(1, 0);
        }
        case LOAD_GLOBAL -> {
          global(readable);
          yield new Effect(0, 1);
        }
        case STORE_GLOBAL -> {
          global(declared);
          yield new Effect(1, 0);
        }
        case NEG, NOT, BIT_NOT -> new Effect(1, 1);
        case GET_FIELD -> {
          text();
          yield new Effect(1, 1);
        }
        case ASSERT -> {
          text();
          yield new Effect(1, 0);
        }
        case ASSERT_EXPR -> new Effect(2, 0);
        case CALL -> new Effect(call(), 1);
        case CALL_VALUE -> new Effect(small(1) + 1, 1);
        case CLOSURE -> new Effect(closure(), 1);
        case NEW_OBJECT -> {
          exists("type", operand(1), module.types().size());
          yield new Effect(2 * small(3), 1);
        }
        case NEW_ENUM -> new Effect(variant(), 1);
        case ENUM_DATA -> new Effect(1, 2);
        case NEW_LIST, NEW_SET, NEW_TUPLE -> new Effect(operand(1), 1);
        case NEW_MAP -> new Effect(2 * operand(1), 1);
        case SET_PATH -> {
          if (small(1) == 0) throw fail("a path needs at least 1 step");
          yield new Effect(2 + small(1), 1);
        }
        case ITER_INIT -> {
          slot(operand(1));
          yield new Effect(1, 0);
        }
        case ITER_NEXT -> {
          slot(operand(1));
          slot(operand(1) - 1);
          yield new Effect(0, 0);
        }
        case NEW_RANGE_STEP -> new Effect(3, 1);
        case ADD,
                SUB,
                MUL,
                DIV,
                MOD,
                CMP_EQ,
                CMP_NE,
                CMP_LT,
                CMP_LE,
                CMP_GT,
                CMP_GE,
                GET_INDEX,
                IN_CHECK,
                NEW_RANGE,
                BIT_AND,
                BIT_OR,
                BIT_XOR,
                BIT_SHL,
                BIT_SHR ->
            new Effect(2, 1);
      };
    }

    private int call() {
      final var name = text();
      final var given = small(3);
      final var function = functions.get(name);
      if (function != null) {
        if (function.parameters() != given) {
          final var taken = count(function.parameters(), "argument");
          throw fail("'" + name + "' takes " + taken + " but gets " + given);
        }
        return given;
      }
      final var builtin = name.startsWith("$") ? name.substring(1) : name;
      if (!BuiltinRegistry.isBuiltin(builtin)) {
        throw fail("function '" + name + "' does not exist");
      }
      if (!BuiltinRegistry.accepts(builtin, given)) {
        throw fail("'" + builtin + "' does not take " + count(given, "argument"));
      }
      return given;
    }

    private int closure() {
      exists("function", operand(1), module.functions().size());
      final var function = module.function(operand(1));
      final var captures = small(3);
      if (function.parameters() + captures > function.locals()) {
        final var values = count(captures, "captured value");
        throw fail("a closure of '" + function.name() + "' has no slots for " + values);
      }
      return captures;
    }

    /** The variants of the enum that the instruction names, which has the variant that it names. */
    private List<EnumInfo.VariantInfo> variants() {
      exists("enum", operand(1), module.enums().size());
      final var variants = module.enumeration(operand(1)).variants();
      exists("variant", operand(3), variants.size());
      return variants;
    }

    private int variant() {
      final var variant = variants().get(operand(3));
      final var given = small(5);
      if (variant.tags().size() != given) {
        final var fields = count(variant.tags().size(), "field");
        throw fail("variant '" + variant.name() + "' has " + fields + " but gets " + given);
      }
      return given;
    }

    private void constant(final Class<?> type, final String description) {
      final var index = operand(1);
      exists("constant", index, module.pool().size());
      if (!type.isInstance(module.pool().get(index))) {
        throw fail("constant " + index + " is not " + description);
      }
    }

    private String text() {
      final var index = operand(1);
      exists("constant", index, module.pool().size());
      return switch (module.pool().get(index)) {
        case ConstantPool.StringEntry(String value) -> value;
        case ConstantPool.NameEntry(String value) -> value;
        default -> throw fail("constant " + index + " is not a text");
      };
    }

    private void global(final Set<String> names) {
      final var name = text();
      if (!names.contains(name)) throw fail("global '" + name + "' is not declared");
    }

    private void slot(final int slot) {
      exists("local slot", slot, locals);
    }

    private void exists(final String kind, final int index, final int size) {
      if (index < 0 || index >= size) throw fail(kind + " " + index + " does not exist");
    }

    private int small(final int distance) {
      return code[position + distance] & 0xFF;
    }

    private int operand(final int distance) {
      return small(distance) << 8 | small(distance + 1);
    }

    private BytecodeException fail(final String reason) {
      return invalid(owner, position, reason);
    }
  }
}
