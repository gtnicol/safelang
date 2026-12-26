package io.safelang.runtime;

import java.io.BufferedInputStream;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * A streaming text-file handle backed by a {@link BufferedInputStream} (mode {@code "r"}) or {@link
 * BufferedWriter} (mode {@code "w"} truncate / {@code "a"} append). Unlike {@link FileHandle}
 * (which buffers the whole file in memory), this reads and writes incrementally so large files can
 * be processed without loading them into the heap.
 */
public class StreamHandle {

  public static long maxRead() {
    return Limits.current().file();
  }

  private final int id;
  private final String path;
  private BufferedInputStream reader;
  private BufferedWriter writer;
  private boolean open = true;

  public StreamHandle(final int id, final String path, final String mode) throws IOException {
    this.id = id;
    this.path = path;
    switch (mode) {
      case "r" -> reader = new BufferedInputStream(Files.newInputStream(Path.of(path)));
      case "w" ->
          writer =
              Files.newBufferedWriter(
                  Path.of(path),
                  StandardCharsets.UTF_8,
                  StandardOpenOption.CREATE,
                  StandardOpenOption.TRUNCATE_EXISTING,
                  StandardOpenOption.WRITE);
      case "a" ->
          writer =
              Files.newBufferedWriter(
                  Path.of(path),
                  StandardCharsets.UTF_8,
                  StandardOpenOption.CREATE,
                  StandardOpenOption.APPEND,
                  StandardOpenOption.WRITE);
      default -> throw new IOException("Invalid stream mode: " + mode + ". Use r, w, or a");
    }
  }

  public int id() {
    return id;
  }

  public String path() {
    return path;
  }

  public boolean isOpen() {
    return open;
  }

  /**
   * Read the next line (without the line terminator), or {@code null} at end of stream. Bounded at
   * {@link Limits#file} bytes so a single attacker-controlled newline-less line cannot allocate
   * until the host OOMs — {@code BufferedReader.readLine()} has no such cap. Terminators {@code
   * \n}, {@code \r}, and {@code \r\n} are all consumed, matching {@code BufferedReader} semantics.
   */
  public String readLine() throws IOException {
    if (reader == null) {
      throw new IOException("stream is not open for reading");
    }
    final var line = new ByteArrayOutputStream();
    var next = reader.read();
    if (next < 0) {
      return null; // EOF, no data
    }
    while (next >= 0 && next != '\n') {
      if (next == '\r') {
        reader.mark(1);
        if (reader.read() != '\n') {
          reader.reset(); // a lone \r terminates; put back the non-\n character
        }
        break;
      }
      if (line.size() >= maxRead()) {
        throw new IOException("line exceeds the " + maxRead() + "-byte limit");
      }
      line.write(next);
      next = reader.read();
    }
    return text(line);
  }

  /**
   * Read up to {@code count} characters, of at most {@link Limits#file} bytes together. An empty
   * string signals end of stream.
   */
  public String read(final int count) throws IOException {
    if (reader == null) {
      throw new IOException("stream is not open for reading");
    }
    if (count < 0 || count > maxRead()) {
      throw new IOException("invalid read count " + count);
    }
    final var characters = new ByteArrayOutputStream();
    for (int i = 0; i < count; i++) {
      final var lead = reader.read();
      if (lead < 0) break;
      characters.write(lead);
      final var more = lead < 0xC0 ? 0 : lead < 0xE0 ? 1 : lead < 0xF0 ? 2 : 3;
      characters.writeBytes(reader.readNBytes(more));
      if (characters.size() > maxRead()) {
        throw new IOException("text exceeds the " + maxRead() + "-byte limit");
      }
    }
    return text(characters);
  }

  private static String text(final ByteArrayOutputStream bytes) throws IOException {
    try {
      final var decoder = StandardCharsets.UTF_8.newDecoder();
      return decoder.decode(ByteBuffer.wrap(bytes.toByteArray())).toString();
    } catch (final CharacterCodingException exception) {
      throw new IOException("not valid UTF-8 text", exception);
    }
  }

  public void write(final String content) throws IOException {
    if (writer == null) {
      throw new IOException("stream is not open for writing");
    }
    writer.write(content);
  }

  public void flush() throws IOException {
    if (writer != null) {
      writer.flush();
    }
  }

  public void close() throws IOException {
    if (open) {
      open = false;
      if (writer != null) {
        writer.flush();
        writer.close();
      }
      if (reader != null) {
        reader.close();
      }
    }
  }
}
