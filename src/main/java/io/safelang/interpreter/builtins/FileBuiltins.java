package io.safelang.interpreter.builtins;

import io.safelang.interpreter.InterpreterException;
import io.safelang.runtime.BuiltinExecutors;
import io.safelang.runtime.FileHandle;
import io.safelang.runtime.Limits;
import io.safelang.runtime.SAFEValue;
import io.safelang.runtime.Size;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

public final class FileBuiltins {

  private FileBuiltins() {}

  /**
   * The text of a file, or null if it has more than {@link Limits#file} bytes. Pipes and devices
   * have no size, so the limit counts what was read.
   */
  private static String text(final Path path) throws IOException {
    final var limit = Limits.current().file();
    if (Files.isRegularFile(path) && Files.size(path) > limit) return null;
    try (var input = Files.newInputStream(path)) {
      // The other methods of the stream need the position in the file, which a pipe does not have.
      final var content = new ByteArrayOutputStream();
      final var part = new byte[8192];
      int count;
      while (content.size() <= limit && (count = input.read(part)) > 0) {
        content.write(part, 0, count);
      }
      final var bytes = content.toByteArray();
      return bytes.length > limit
          ? null
          : StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
    }
  }

  private static String reason(final IOException exception) {
    return exception instanceof CharacterCodingException
        ? "not valid UTF-8 text"
        : exception.getMessage();
  }

  public static void register(
      final BuiltinExecutors executors,
      final Map<Integer, FileHandle> handles,
      final AtomicInteger counter,
      final io.safelang.runtime.HostPolicy policy) {
    // Simple file I/O
    executors.register(
        "read",
        args -> {
          try {
            final var path = args.getFirst().asString();
            final var content = text(policy.resolve(path));
            if (content == null) {
              throw new InterpreterException(
                  "File exceeds the " + Limits.current().file() + "-byte read limit: " + path);
            }
            return SAFEValue.ofString(content);
          } catch (IOException exception) {
            throw new InterpreterException("Cannot read file: " + reason(exception), exception);
          }
        });

    executors.register(
        "write",
        args -> {
          try {
            final var path = args.getFirst().asString();
            final var content = args.get(1).asString();
            Files.writeString(policy.resolve(path), content);
            return SAFEValue.ofVoid();
          } catch (IOException exception) {
            throw new InterpreterException(
                "Cannot write file: " + exception.getMessage(), exception);
          }
        });

    executors.register(
        "appendfile",
        args -> {
          try {
            final var path = args.getFirst().asString();
            final var content = args.get(1).asString();
            Files.writeString(
                policy.resolve(path),
                content,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND);
            return SAFEValue.ofVoid();
          } catch (IOException exception) {
            throw new InterpreterException(
                "Cannot append to file: " + exception.getMessage(), exception);
          }
        });

    executors.register(
        "exists",
        args -> {
          try {
            final var path = args.getFirst().asString();
            return SAFEValue.ofBoolean(Files.exists(policy.resolve(path)));
          } catch (IOException escape) {
            return SAFEValue.ofBoolean(false); // outside the jail ⇒ not visible
          }
        });

    executors.register(
        "delete",
        args -> {
          try {
            final var path = args.getFirst().asString();
            return SAFEValue.ofBoolean(Files.deleteIfExists(policy.resolve(path)));
          } catch (IOException exception) {
            throw new InterpreterException(
                "Cannot delete file: " + exception.getMessage(), exception);
          }
        });

    executors.register(
        "lines",
        args -> {
          try {
            final var path = args.getFirst().asString();
            final var content = text(policy.resolve(path));
            if (content == null) {
              throw new InterpreterException(
                  "File exceeds the " + Limits.current().file() + "-byte read limit: " + path);
            }
            return SAFEValue.ofList(content.lines().map(SAFEValue::ofString).toList());
          } catch (IOException exception) {
            throw new InterpreterException("Cannot read file: " + reason(exception), exception);
          }
        });

    // Handle-based file I/O
    executors.register(
        "fileopen",
        args -> {
          final var path = args.getFirst().asString();
          final var mode = args.get(1).asString();
          if (!"r".equals(mode) && !"w".equals(mode) && !"a".equals(mode)) {
            return SAFEValue.ofEnum(
                "OpenResult",
                "Err",
                List.of(SAFEValue.ofString("Invalid mode: " + mode + ". Use r, w, or a")));
          }
          final Path resolved;
          try {
            resolved = policy.resolve(path);
          } catch (IOException escape) {
            return SAFEValue.ofEnum(
                "OpenResult",
                "Err",
                List.of(SAFEValue.ofString("Cannot open file: " + escape.getMessage())));
          }
          final var id = counter.getAndIncrement();
          final var handle = new FileHandle(id, resolved.toString(), mode);
          if ("r".equals(mode)) {
            try {
              final var content = text(resolved);
              if (content == null) {
                return SAFEValue.ofEnum(
                    "OpenResult",
                    "Err",
                    List.of(
                        SAFEValue.ofString(
                            "File exceeds the "
                                + Limits.current().file()
                                + "-byte read limit: "
                                + path)));
              }
              handle.setContent(content);
            } catch (IOException exception) {
              return SAFEValue.ofEnum(
                  "OpenResult",
                  "Err",
                  List.of(SAFEValue.ofString("Cannot open file: " + reason(exception))));
            }
          } else {
            handle.setBuffer(new StringBuilder());
          }
          handles.put(id, handle);
          return SAFEValue.ofEnum("OpenResult", "Ok", List.of(file(id, path)));
        });

    executors.register(
        "fileclose",
        args -> {
          final var id = args.getFirst().asIndex();
          final var handle = handles.get(id);
          if (handle == null || !handle.isOpen()) {
            return SAFEValue.ofVoid();
          }
          // close() flushes the write/append buffer to disk (the same flush the interpreter/VM
          // cleanup path now invokes), so an early-exiting script does not lose buffered writes.
          try {
            handle.close();
          } catch (IOException exception) {
            throw new InterpreterException(
                "Cannot write file on close: " + exception.getMessage(), exception);
          } finally {
            handles.remove(id);
          }
          return SAFEValue.ofVoid();
        });

    executors.register(
        "fileread",
        args -> {
          final var id = args.getFirst().asIndex();
          final var handle = handles.get(id);
          if (handle == null || !handle.isOpen()) {
            return SAFEValue.ofEnum(
                "ReadResult", "Err", List.of(SAFEValue.ofString("Invalid or closed file handle")));
          }
          if (!"r".equals(handle.mode())) {
            return SAFEValue.ofEnum(
                "ReadResult",
                "Err",
                List.of(SAFEValue.ofString("Cannot read from a write-mode handle")));
          }
          return SAFEValue.ofEnum(
              "ReadResult", "Ok", List.of(SAFEValue.ofString(handle.content())));
        });

    executors.register(
        "filewrite",
        args -> {
          final var id = args.getFirst().asIndex();
          final var content = args.get(1).asString();
          final var handle = handles.get(id);
          if (handle == null || !handle.isOpen()) {
            return SAFEValue.ofEnum(
                "WriteResult", "Err", List.of(SAFEValue.ofString("Invalid or closed file handle")));
          }
          if ("r".equals(handle.mode())) {
            return SAFEValue.ofEnum(
                "WriteResult",
                "Err",
                List.of(SAFEValue.ofString("Cannot write to a read-mode handle")));
          }
          // The write handle buffers in memory until fileclose — bound it like a read.
          if (handle.size() + Size.bytes(content) > Limits.current().file()) {
            return SAFEValue.ofEnum(
                "WriteResult",
                "Err",
                List.of(
                    SAFEValue.ofString(
                        "Buffered write exceeds the " + Limits.current().file() + "-byte limit")));
          }
          handle.append(content);
          return SAFEValue.ofEnum("WriteResult", "Done", List.of());
        });

    executors.register(
        "filereadlines",
        args -> {
          final var id = args.getFirst().asIndex();
          final var handle = handles.get(id);
          if (handle == null || !handle.isOpen()) {
            return SAFEValue.ofEnum(
                "LinesResult", "Err", List.of(SAFEValue.ofString("Invalid or closed file handle")));
          }
          if (!"r".equals(handle.mode())) {
            return SAFEValue.ofEnum(
                "LinesResult",
                "Err",
                List.of(SAFEValue.ofString("Cannot read lines from a write-mode handle")));
          }
          final var lines = handle.content().split("\n", -1);
          final List<SAFEValue> result = new ArrayList<>();
          for (final var line : lines) {
            result.add(SAFEValue.ofString(line));
          }
          return SAFEValue.ofEnum("LinesResult", "Ok", List.of(SAFEValue.ofList(result)));
        });

    executors.register(
        "filevalid",
        args -> {
          final var id = args.getFirst().asIndex();
          final var handle = handles.get(id);
          return SAFEValue.ofBoolean(handle != null && handle.isOpen());
        });

    executors.register(
        "fileload",
        args -> {
          final var path = args.getFirst().asString();
          try {
            final var content = text(policy.resolve(path));
            if (content == null) {
              return SAFEValue.ofEnum(
                  "ReadResult",
                  "Err",
                  List.of(
                      SAFEValue.ofString(
                          "File exceeds the "
                              + Limits.current().file()
                              + "-byte read limit: "
                              + path)));
            }
            return SAFEValue.ofEnum("ReadResult", "Ok", List.of(SAFEValue.ofString(content)));
          } catch (IOException exception) {
            return SAFEValue.ofEnum(
                "ReadResult",
                "Err",
                List.of(SAFEValue.ofString("Cannot read file: " + reason(exception))));
          }
        });

    executors.register(
        "filesave",
        args -> {
          final var path = args.getFirst().asString();
          final var content = args.get(1).asString();
          try {
            Files.writeString(policy.resolve(path), content);
            return SAFEValue.ofEnum("WriteResult", "Done", List.of());
          } catch (IOException exception) {
            return SAFEValue.ofEnum(
                "WriteResult",
                "Err",
                List.of(SAFEValue.ofString("Cannot write file: " + exception.getMessage())));
          }
        });

    // B5 — Directory ops
    executors.register(
        "listdir",
        args -> {
          final var path = args.getFirst().asString();
          // Sort by filename so iteration order is deterministic across
          // filesystems — Files.list() yields OS-specific order otherwise.
          try (var stream = Files.list(policy.resolve(path))) {
            final var results = new ArrayList<SAFEValue>();
            stream
                .map(p -> p.getFileName().toString())
                .sorted()
                .forEach(name -> results.add(SAFEValue.ofString(name)));
            return SAFEValue.ofList(results);
          } catch (final IOException exception) {
            throw new InterpreterException(
                "Cannot list directory '" + path + "': " + exception.getMessage(), exception);
          }
        });

    executors.register(
        "mkdir",
        args -> {
          try {
            Files.createDirectories(policy.resolve(args.getFirst().asString()));
            return SAFEValue.ofBoolean(true);
          } catch (IOException e) {
            return SAFEValue.ofBoolean(false);
          }
        });

    executors.register(
        "rmdir",
        args -> {
          try {
            final var path = policy.resolve(args.getFirst().asString());
            if (!Files.isDirectory(path)) {
              return SAFEValue.ofBoolean(false);
            }
            return SAFEValue.ofBoolean(Files.deleteIfExists(path));
          } catch (IOException e) {
            return SAFEValue.ofBoolean(false);
          }
        });

    executors.register(
        "isdir",
        args -> {
          try {
            return SAFEValue.ofBoolean(
                Files.isDirectory(policy.resolve(args.getFirst().asString())));
          } catch (IOException escape) {
            return SAFEValue.ofBoolean(false);
          }
        });
  }

  private static SAFEValue file(final int id, final String path) {
    final Map<String, SAFEValue> fields = new LinkedHashMap<>();
    fields.put("id", SAFEValue.ofInt(id));
    fields.put("path", SAFEValue.ofString(path));
    return SAFEValue.ofObject("File", fields);
  }
}
