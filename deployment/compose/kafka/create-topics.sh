#!/bin/sh
# Creates CommerceFlow topics on the local single-node broker. Idempotent (--if-not-exists).
#
# DEVELOPMENT TOPOLOGY: replication factor 1 on one broker. Losing the broker's volume loses
# messages; this is not high availability.
#
# Business topics: 3 partitions (messages are keyed by order id; ordering is per partition only),
# retention 24 h. Dead-letter topics: 1 partition, retention 7 days, for inspection and redrive.
set -eu

BOOTSTRAP="${BOOTSTRAP:-kafka:29092}"
TOPICS_BIN=/opt/kafka/bin/kafka-topics.sh

create() {
  name="$1"; partitions="$2"; retention_ms="$3"
  "$TOPICS_BIN" --bootstrap-server "$BOOTSTRAP" --create --if-not-exists \
    --topic "$name" --partitions "$partitions" --replication-factor 1 \
    --config retention.ms="$retention_ms" --config max.message.bytes=1048576
}

for topic in inventory.commands inventory.events payment.commands payment.events order.events; do
  create "$topic" 3 86400000
  create "$topic.dlq" 1 604800000
done

"$TOPICS_BIN" --bootstrap-server "$BOOTSTRAP" --list
