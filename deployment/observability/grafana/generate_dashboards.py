"""Generates the provisioned Grafana dashboards in ./dashboards.

Run after changing a panel: python deployment/observability/grafana/generate_dashboards.py
The JSON output is committed; Grafana reads it read-only.
"""
import json
import os

OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "dashboards")
DS = {"type": "prometheus", "uid": "prometheus"}


def panel(title, exprs, unit="short", kind="timeseries", w=12, h=8, desc=None):
    targets = [{"datasource": DS, "expr": e, "legendFormat": l, "refId": chr(65 + i)}
               for i, (e, l) in enumerate(exprs)]
    p = {"type": kind, "title": title, "datasource": DS, "targets": targets,
         "fieldConfig": {"defaults": {"unit": unit}, "overrides": []},
         "gridPos": {"w": w, "h": h}}
    if kind == "timeseries":
        p["options"] = {"legend": {"displayMode": "table", "placement": "bottom", "calcs": ["lastNotNull", "max"]},
                        "tooltip": {"mode": "multi"}}
    if kind == "stat":
        p["options"] = {"reduceOptions": {"calcs": ["lastNotNull"]}, "colorMode": "value"}
    if desc:
        p["description"] = desc
    return p


def dashboard(uid, title, description, panels):
    x = y = 0
    row_h = 0
    for i, p in enumerate(panels):
        gp = p["gridPos"]
        if x + gp["w"] > 24:
            x, y = 0, y + row_h
            row_h = 0
        gp["x"], gp["y"] = x, y
        x += gp["w"]
        row_h = max(row_h, gp["h"])
        p["id"] = i + 1
    return {"uid": uid, "title": title, "description": description, "tags": ["commerceflow"],
            "schemaVersion": 39, "version": 1, "editable": False, "refresh": "10s",
            "time": {"from": "now-30m", "to": "now"}, "timezone": "utc", "panels": panels,
            "templating": {"list": []}, "annotations": {"list": []}}


R = "[1m]"
dashboards = [
    dashboard("cf-api-red", "CommerceFlow: API (RED)",
              "Rate, errors and duration per service. http.server.requests uses URI templates, so labels stay bounded.", [
        panel("Requests per second", [(f'sum by (job) (rate(http_server_requests_seconds_count{R}))', "{{job}}")], "reqps"),
        panel("Server errors (5xx) per second", [(f'sum by (job) (rate(http_server_requests_seconds_count{{status=~"5.."}}{R}))', "{{job}}")], "reqps"),
        panel("p95 latency", [(f'histogram_quantile(0.95, sum by (job, le) (rate(http_server_requests_seconds_bucket{R})))', "{{job}}")], "s"),
        panel("Client errors (4xx) per second", [(f'sum by (job, status) (rate(http_server_requests_seconds_count{{status=~"4.."}}{R}))', "{{job}} {{status}}")], "reqps",
              desc="Includes legitimate outcomes: 401/403 (auth), 409/412 (conflicts), 422 (unavailable products), 429 (rate limited)."),
        panel("Gateway rate-limit decisions", [(f'sum by (policy, result) (rate(gateway_ratelimit_decisions_total{R}))', "{{policy}} {{result}}")], "reqps"),
        panel("Order placement p95 (order-service)", [(f'histogram_quantile(0.95, sum by (le) (rate(http_server_requests_seconds_bucket{{job="order-service", uri="/api/v1/orders", method="POST"}}{R})))', "POST /api/v1/orders")], "s"),
    ]),
    dashboard("cf-checkout", "CommerceFlow: checkout funnel",
              "Business outcomes. Declines are legitimate outcomes, not infrastructure errors.", [
        panel("Orders accepted (202) per minute", [(f'sum(rate(http_server_requests_seconds_count{{job="order-service", uri="/api/v1/orders", method="POST", status="202"}}{R})) * 60', "accepted")], "short"),
        panel("Saga transitions per minute", [(f'sum by (to) (rate(saga_transitions_total{R})) * 60', "{{to}}")], "short"),
        panel("Outcomes since order-service start", [('sum by (to) (saga_transitions_total{to=~"CONFIRMED|FAILED|MANUAL_REVIEW"})', "{{to}}")], "short", kind="stat", w=12, h=6,
              desc="Raw counters (exact). They restart at zero when the service restarts."),
        panel("Payment outcomes since payment-service start", [('sum by (kind, status) (payments_outcomes_total)', "{{kind}} {{status}}")], "short", kind="stat", w=12, h=6,
              desc="DECLINED and a rejected capture (FAILED) are business outcomes, not infrastructure errors."),
        panel("Notifications sent per minute", [(f'sum(rate(notifications_sent_total{R})) * 60', "sent")], "short"),
        panel("Duplicates absorbed (inbox) per minute", [(f'sum by (job) (rate(inbox_duplicates_total{R})) * 60', "{{job}}")], "short"),
    ]),
    dashboard("cf-saga-backlog", "CommerceFlow: saga and backlogs",
              "Work that is waiting. Alerts: StuckOrders, OutboxBacklogAge, OutboxMessagesFailed, MessagesDeadLettered, ConsumerLag.", [
        panel("Running sagas by state", [('sum by (state) (saga_active)', "{{state}}")], "short"),
        panel("Oldest running saga age", [('max(saga_oldest_active_age_seconds)', "oldest")], "s"),
        panel("Outbox pending", [('max by (job) (outbox_pending)', "{{job}}")], "short"),
        panel("Oldest pending outbox message", [('max by (job) (outbox_oldest_pending_age_seconds)', "{{job}}")], "s"),
        panel("Dead-lettered since start", [('sum by (job, topic) (messaging_dead_lettered_total) or vector(0)', "{{job}} {{topic}}")], "short", kind="stat", w=8, h=6),
        panel("Outbox failed (blocking)", [('max by (job) (outbox_failed)', "{{job}}")], "short", kind="stat", w=8, h=6),
        panel("Orders in manual review", [('max(orders_manual_review)', "review")], "short", kind="stat", w=8, h=6),
        panel("Consumer lag (max records)", [('max by (job) (kafka_consumer_fetch_manager_records_lag_max)', "{{job}}")], "short"),
        panel("Outbox publish rate and failures", [(f'sum by (job) (rate(outbox_published_total{R}))', "{{job}} published"), (f'sum by (job) (rate(outbox_publish_failures_total{R}))', "{{job}} failed")], "ops"),
    ]),
    dashboard("cf-inventory-payments", "CommerceFlow: inventory, payments and cache",
              "Domain signals of the downstream services.", [
        panel("Payment outcomes per minute", [(f'sum by (kind, status) (rate(payments_outcomes_total{R})) * 60', "{{kind}} {{status}}")], "short"),
        panel("Unknown provider outcomes and reconciliation", [(f'sum(rate(payments_unknown_total{R})) * 60', "unknown/min"), (f'sum(rate(payments_reconciled_total{R})) * 60', "reconciled/min"), ('max(payments_reconciliation_backlog)', "backlog")], "short"),
        panel("Reservations expired by the safety net", [(f'sum(increase(inventory_reservations_expired_total[5m]))', "expired / 5 min")], "short"),
        panel("Payments escalated to review since start", [('sum(payments_escalated_total) or vector(0)', "escalated")], "short", kind="stat"),
        panel("Product cache hit ratio", [(f'sum(rate(catalog_cache_requests_total{{result="hit"}}{R})) / clamp_min(sum(rate(catalog_cache_requests_total{R})), 1e-9)', "hit ratio")], "percentunit"),
        panel("Product cache results", [(f'sum by (result) (rate(catalog_cache_requests_total{R}))', "{{result}}")], "ops"),
    ]),
    dashboard("cf-runtime", "CommerceFlow: runtime and resources",
              "JVM, database pools, Tomcat threads and circuit breakers per service.", [
        panel("Heap used", [('sum by (job) (jvm_memory_used_bytes{area="heap"})', "{{job}}")], "bytes"),
        panel("Process CPU", [('max by (job) (process_cpu_usage)', "{{job}}")], "percentunit"),
        panel("DB pool: active connections", [('max by (job) (hikaricp_connections_active)', "{{job}}")], "short"),
        panel("DB pool: threads waiting", [('max by (job) (hikaricp_connections_pending)', "{{job}}")], "short"),
        panel("Tomcat busy threads", [('max by (job) (tomcat_threads_busy_threads)', "{{job}}")], "short"),
        panel("Circuit breaker state (1 = open)", [('max by (job, name) (resilience4j_circuitbreaker_state{state="open"})', "{{job}} {{name}}")], "short"),
        panel("GC pause rate", [(f'sum by (job) (rate(jvm_gc_pause_seconds_sum{R}))', "{{job}}")], "s"),
        panel("Live threads", [('max by (job) (jvm_threads_live_threads)', "{{job}}")], "short"),
    ]),
]

os.makedirs(OUT, exist_ok=True)
for d in dashboards:
    with open(os.path.join(OUT, d["uid"] + ".json"), "w", encoding="utf-8", newline="\n") as f:
        json.dump(d, f, indent=2)
        f.write("\n")
    print(d["uid"], len(d["panels"]), "panels")
