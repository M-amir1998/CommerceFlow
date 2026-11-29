# Redriving dead-lettered messages

A consumer sends a message to `<topic>.dlq` when it cannot process it: poison (malformed,
unknown type or version, invalid payload), or an unexpected error that persisted through three
quick retries (see `ConsumerErrorHandling`). Database outages never dead-letter: the consumer
waits and retries. The alert `MessagesDeadLettered` fires on any new dead letter.

A redrive is the step **after** the cause is fixed: the producer bug, the consumer bug, or the
missing data. Redriving a message whose cause is still there sends it straight back to the DLQ.

## The tool

`tools/dlq-redrive` builds an executable jar with no Spring context:

```bash
./mvnw -q -pl tools/dlq-redrive -am package -DskipTests
TOOL=tools/dlq-redrive/target/dlq-redrive-0.2.0-SNAPSHOT.jar

# 1. Look (metadata only: key, event id and type, original topic, exception class, size)
java -jar $TOOL list --bootstrap 127.0.0.1:9092 --topic inventory.commands.dlq

# 2. Dry run: what would happen, nothing is sent or audited
java -jar $TOOL redrive --bootstrap 127.0.0.1:9092 --topic inventory.commands.dlq \
     --records 0:12,0:13 --operator alice --reason "inventory 1.4.2 fixes the NPE"

# 3. Redrive for real
java -jar $TOOL redrive ... --yes
```

Exit codes: 0 success, 1 something was refused or failed, 2 usage error.

## Safety rules (enforced, and tested in `DlqRedriveIT`)

| Rule | Why |
|---|---|
| Only `*.dlq` topics, only back to the topic without `.dlq`, and only when that is also the record's recorded original topic | A record can never be injected into a different stream |
| Explicit `partition:offset` selection; there is no "all" | A redrive is a decision per message, not a bulk operation |
| A dry run unless `--yes` | Look before you send |
| An operator name and a reason are required | Accountability |
| Already-redriven records are refused (`REFUSED_ALREADY_REDRIVEN`) | A repeated command cannot flood consumers |
| Key, value and contract headers are unchanged; `kafka_dlt-*` headers are removed; `cf-redrive-by`, `cf-redrive-at` and `cf-redrive-source` are added | Ordering by key is kept. The same event id means the consumer's inbox still drops a message that was in fact processed. The record shows where it came from |
| Payloads are never printed or written to the audit log | They may contain business data |
| The DLQ is read without a consumer group and nothing is committed | Inspecting does not change anyone's offsets |

## Audit log

`dlq-redrive-audit.jsonl` (or `--audit <file>`): one JSON line per redriven record, appended
after the broker acknowledged it, synced to disk:

```json
{"at":"2026-11-29T12:00:00Z","operator":"alice","reason":"inventory 1.4.2 fixes the NPE","source":"inventory.commands.dlq/0/12","target":"inventory.commands","eventId":"…","eventType":"ReserveInventory","valueBytes":412}
```

The file is the tool's memory of what has been redriven, so keep it with the operations records
for the environment. In this repository `dlq-redrive-audit*.jsonl` is git-ignored.

## Limitations

- The audit is a local file, not a tamper-proof store. In a shared environment, the tool would
  write the audit to a database or an append-only topic, and an operator identity would come from
  SSO rather than a flag.
- The duplicate check is per audit file. Two operators with two files could redrive the same
  record twice. The consumers' inbox still makes the second delivery a no-op.
