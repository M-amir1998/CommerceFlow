package io.github.mamir1998.commerceflow.tools.redrive;

import io.github.mamir1998.commerceflow.tools.redrive.RedriveService.Coordinate;
import io.github.mamir1998.commerceflow.tools.redrive.RedriveService.DeadLetter;
import io.github.mamir1998.commerceflow.tools.redrive.RedriveService.Outcome;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Operator CLI for dead-letter topics. See docs/operations/dlq-redrive.md.
 *
 * <pre>
 * java -jar dlq-redrive.jar list    --bootstrap 127.0.0.1:9092 --topic inventory.commands.dlq
 * java -jar dlq-redrive.jar redrive --bootstrap 127.0.0.1:9092 --topic inventory.commands.dlq \
 *      --records 0:12,0:13 --operator alice --reason "fixed in 1.4.2"            # dry run
 * java -jar dlq-redrive.jar redrive ... --yes                                     # really
 * </pre>
 *
 * Exit codes: 0 success, 1 something was refused or failed, 2 usage error.
 */
public final class DlqRedrive {

  private DlqRedrive() {}

  public static void main(String[] args) {
    System.exit(run(args, System.out, Clock.systemUTC()));
  }

  static int run(String[] args, PrintStream out, Clock clock) {
    if (args.length == 0 || !(args[0].equals("list") || args[0].equals("redrive"))) {
      usage(out);
      return 2;
    }
    Map<String, String> opts = new HashMap<>();
    boolean apply = false;
    List<String> rest = Arrays.asList(args).subList(1, args.length);
    for (int i = 0; i < rest.size(); i++) {
      String a = rest.get(i);
      if (a.equals("--yes")) {
        apply = true;
      } else if (a.startsWith("--") && i + 1 < rest.size()) {
        opts.put(a.substring(2), rest.get(++i));
      } else {
        usage(out);
        return 2;
      }
    }
    String bootstrap = opts.getOrDefault("bootstrap", "127.0.0.1:9092");
    String topic = opts.get("topic");
    AuditLog audit = new AuditLog(Path.of(opts.getOrDefault("audit", "dlq-redrive-audit.jsonl")));
    RedriveService service = new RedriveService(bootstrap, audit, clock);
    try {
      if (args[0].equals("list")) {
        List<DeadLetter> letters =
            service.list(topic, Integer.parseInt(opts.getOrDefault("max", "100")));
        out.printf("%d record(s) in %s%n", letters.size(), topic);
        for (DeadLetter d : letters) {
          out.printf(
              "%s key=%s type=%s event=%s from=%s exception=%s bytes=%d at=%s%s%n",
              d.at(),
              d.key(),
              d.eventType(),
              d.eventId(),
              d.originalTopic(),
              d.exception(),
              d.valueBytes(),
              d.timestamp(),
              d.alreadyRedriven() ? " [already redriven]" : "");
        }
        return 0;
      }
      String records = opts.get("records");
      if (records == null) {
        usage(out);
        return 2;
      }
      List<Coordinate> selection =
          Arrays.stream(records.split(",")).map(String::trim).map(Coordinate::parse).toList();
      List<Outcome> outcomes =
          service.redrive(topic, selection, opts.get("operator"), opts.get("reason"), apply);
      out.println(apply ? "REDRIVE" : "DRY RUN (nothing sent; add --yes to redrive)");
      boolean allGood = true;
      for (Outcome o : outcomes) {
        out.printf("%s %s%n", o.at(), o.result());
        allGood &= o.result().startsWith("REDRIVEN") || o.result().startsWith("WOULD");
      }
      return allGood ? 0 : 1;
    } catch (IllegalArgumentException e) {
      out.println("error: " + e.getMessage());
      return 2;
    }
  }

  private static void usage(PrintStream out) {
    out.println(
        """
        usage:
          list    --topic <topic>.dlq [--bootstrap host:port] [--max 100] [--audit file]
          redrive --topic <topic>.dlq --records p:o[,p:o...] --operator <name> --reason <text>
                  [--bootstrap host:port] [--audit file] [--yes]
        redrive is a dry run unless --yes is given.""");
  }
}
