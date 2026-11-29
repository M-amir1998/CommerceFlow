package io.github.mamir1998.commerceflow.tools.redrive;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Append-only audit log of redrives, one JSON object per line. It records who redrove which record,
 * why and when, but never the payload. Lines are only ever appended. The file is also the memory
 * that stops the same DLQ record from being redriven twice.
 */
public class AuditLog {

  private static final Pattern SOURCE = Pattern.compile("\"source\":\"([^\"]+)\"");

  private final Path file;

  public AuditLog(Path file) {
    this.file = file;
  }

  public record Entry(
      Instant at,
      String operator,
      String reason,
      String source,
      String target,
      String eventId,
      String eventType,
      int valueBytes) {}

  public synchronized void append(Entry e) {
    String line =
        "{\"at\":"
            + json(e.at().toString())
            + ",\"operator\":"
            + json(e.operator())
            + ",\"reason\":"
            + json(e.reason())
            + ",\"source\":"
            + json(e.source())
            + ",\"target\":"
            + json(e.target())
            + ",\"eventId\":"
            + json(e.eventId())
            + ",\"eventType\":"
            + json(e.eventType())
            + ",\"valueBytes\":"
            + e.valueBytes()
            + "}\n";
    try {
      Path parent = file.toAbsolutePath().getParent();
      if (parent != null) {
        Files.createDirectories(parent);
      }
      Files.writeString(
          file,
          line,
          StandardCharsets.UTF_8,
          StandardOpenOption.CREATE,
          StandardOpenOption.APPEND,
          StandardOpenOption.WRITE,
          StandardOpenOption.SYNC);
    } catch (IOException ex) {
      throw new UncheckedIOException(ex);
    }
  }

  /** {@code <dlq topic>/<partition>/<offset>} of every record already redriven. */
  public Set<String> redrivenSources() {
    Set<String> sources = new HashSet<>();
    if (!Files.exists(file)) {
      return sources;
    }
    try {
      for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
        Matcher m = SOURCE.matcher(line);
        if (m.find()) {
          sources.add(m.group(1));
        }
      }
    } catch (IOException ex) {
      throw new UncheckedIOException(ex);
    }
    return sources;
  }

  static String json(String value) {
    if (value == null) {
      return "null";
    }
    StringBuilder b = new StringBuilder("\"");
    for (char c : value.toCharArray()) {
      switch (c) {
        case '"' -> b.append("\\\"");
        case '\\' -> b.append("\\\\");
        case '\n' -> b.append("\\n");
        case '\r' -> b.append("\\r");
        case '\t' -> b.append("\\t");
        default -> {
          if (c < 0x20) {
            b.append(String.format("\\u%04x", (int) c));
          } else {
            b.append(c);
          }
        }
      }
    }
    return b.append('"').toString();
  }
}
