package io.github.mamir1998.commerceflow.tools.redrive;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Argument validation and the audit log, without a broker. */
class DlqRedriveTest {

  @TempDir Path dir;

  private int run(String... args) {
    return DlqRedrive.run(
        args,
        new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
        Clock.systemUTC());
  }

  @Test
  void refusesAnythingButAnExplicitDlqSelectionWithOperatorAndReason() {
    assertThat(run()).isEqualTo(2);
    assertThat(run("purge", "--topic", "x.dlq")).isEqualTo(2);
    // Not a dead-letter topic: refused before any connection is made.
    assertThat(run("list", "--topic", "inventory.commands")).isEqualTo(2);
    assertThat(
            run(
                "redrive",
                "--topic",
                "inventory.commands.dlq",
                "--operator",
                "al",
                "--reason",
                "x"))
        .as("no records selected")
        .isEqualTo(2);
    assertThat(
            run(
                "redrive",
                "--topic",
                "inventory.commands.dlq",
                "--records",
                "0:1",
                "--operator",
                "bad name!",
                "--reason",
                "x"))
        .isEqualTo(2);
    assertThat(
            run(
                "redrive",
                "--topic",
                "inventory.commands.dlq",
                "--records",
                "0:1",
                "--operator",
                "alice",
                "--reason",
                " "))
        .isEqualTo(2);
  }

  @Test
  void theAuditLogAppendsEscapedLinesAndRemembersSources() throws Exception {
    AuditLog log = new AuditLog(dir.resolve("audit.jsonl"));
    assertThat(log.redrivenSources()).isEmpty();
    log.append(
        new AuditLog.Entry(
            Instant.parse("2026-11-29T12:00:00Z"),
            "alice",
            "bug \"42\" fixed\nin 1.4.2",
            "inventory.commands.dlq/0/7",
            "inventory.commands",
            "e-1",
            "ReserveInventory",
            321));
    log.append(
        new AuditLog.Entry(
            Instant.parse("2026-11-29T12:01:00Z"),
            "bob",
            "retry",
            "payment.commands.dlq/0/3",
            "payment.commands",
            null,
            null,
            10));
    var lines = Files.readAllLines(dir.resolve("audit.jsonl"));
    assertThat(lines).hasSize(2);
    assertThat(lines.get(0))
        .contains("\"reason\":\"bug \\\"42\\\" fixed\\nin 1.4.2\"")
        .contains("\"valueBytes\":321");
    assertThat(lines.get(1)).contains("\"eventId\":null");
    assertThat(log.redrivenSources())
        .containsExactlyInAnyOrder("inventory.commands.dlq/0/7", "payment.commands.dlq/0/3");
  }
}
