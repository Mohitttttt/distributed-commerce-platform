# ADR-0009: Notification delivery, retry and recipient addresses

- **Status:** Accepted (Phase 6, 2026-12-06; implements `PROJECT_SPEC.md` §4.7 and the Phase 6 exit
  criterion "duplicate event test green")
- **Scope:** `notification-service`; `UserRegistered` publication in `identity-service`; the
  `notification` and order-admin gateway routes; the Mailpit service in Compose (profile `mail`)

## Context

Notification consumes the four order outcomes, `OrderReconciliationRequired` and `UserRegistered`
from `notification.events.q`. It persists one notification per source event and delivers it either
as a structured log line or through a local SMTP catcher. The specification fixes:

- idempotency per `sourceEventId`;
- retry with backoff, then parking in a DLQ;
- `GET /api/v1/notifications` for the caller's own notifications.

The queue, its DLQ and its policy were provisioned in Phase 0:
- `delivery-limit` is 4, which ADR-0003 gate G1 measured as five deliveries;
- the broker delays redeliveries by 2, 4, 6 and 8 s;
- the dead-letter strategy is at-least-once.

The broker lets `notification-service` read only its queue; it may publish nothing.

Four choices were open:

1. how to send through a remote mail server without holding a database transaction open (AGENTS.md:
   no remote calls inside a transaction), while keeping broker retry and the DLQ;
2. where a customer's email address comes from, given that order events carry only `customerId`;
3. how SMTP delivery is done without adding a mail library;
4. who publishes `UserRegistered`.

## Decision

### 1. No transaction across delivery; the broker retries; the service counts

The shared consumer (`InboxDispatcher`) normally runs a handler in one transaction with the
`processed_message` insert. Sending mail inside it would hold that transaction, its connection and
the inbox row lock for as long as the mail server takes. Notification's handlers are therefore
registered **self-transacted** (`InboxHandlers.onSelfTransacted`, a common-messaging option that
other services do not use). The dispatcher checks that the message is not yet processed, runs the
handler with no transaction open, and inserts the `processed_message` row only after the handler
returns. An exception settles exactly as before (retry or reject) and leaves no inbox row. The
handler must then be idempotent by itself:

- **Claim and count** (short transaction). The notification is created (unique
  `source_event_id`) and claimed until now + `claim-lease` (default 2 min), and one attempt is
  counted. Only a `PENDING` notification that nobody holds can be claimed:
  - already `SENT`: nothing is sent;
  - already `FAILED`: it was parked, so this delivery is parked too;
  - claimed by a concurrent delivery of the same event: this delivery is retried by the broker.
    By the next delivery the other one has finished.
- **Send** with no transaction open. The SMTP client bounds the whole exchange to 8 × its timeout
  (40 s by default). The lease must be at least twice that, so a delivery in progress is never
  taken over. Startup fails otherwise.
- **Record** (short transaction). `SENT`, or the failure, is stored and the claim released, and
  then the inbox row is written. If the consumer stops between sending and recording, the claim
  expires and the broker redelivers. This is the one case in which a message can be sent twice
  (at least once, never silently lost).
- **Transient failures** (connection errors, SMTP 4xx) are rethrown. The dispatcher rejects with
  requeue, and the broker redelivers after its delay. On the last delivery the queue allows
  (`dcp.notification.max-attempts` = delivery-limit + 1 = 5), the notification is marked `FAILED`.
  The broker then parks the event in `notification.events.q.dlq`.
- **Permanent failures** (SMTP 5xx, an undeliverable address) mark the notification `FAILED` and
  reject the event without requeue, so it is parked at once.

No retry scheduler or second queue is added. The backoff and the DLQ are the broker's, already
verified by ADR-0003. The DLQ is authoritative. `FAILED` is the service's record of the same fact.
If a delivery fails before reaching the handler (for example, the database is down), the stored
count can lag the broker's count.

### 2. Recipient addresses come from `UserRegistered`

A service never reads another service's database (AGENTS.md rule 6).
- **Customers:** `UserRegistered` carries the normalised email. Notification keeps it in its own
  `recipient` table (first registration wins; identity never re-registers an id).
- **No known address:** the notification is stored with channel `IN_APP` and is visible through
  the API only.
- **Operator notifications** (`RECONCILIATION_REQUIRED`) have no user. They go to
  `dcp.notification.operator-address`.

Templates render only facts from the event: no recomputed amounts, and no email address in the
body. The log channel masks addresses.

### 3. A minimal SMTP client, no mail library

`spring-boot-starter-mail` is not among the verified dependencies (ADR-0001), and AGENTS.md rule 7
forbids unrequested dependencies. The only SMTP target is a local catcher. `SmtpNotifier` is a
small plain-text SMTP client on the JDK's sockets:
- `EHLO`, `MAIL`, `RCPT`, `DATA` with dot-stuffing, `QUIT`;
- RFC 2047 subjects;
- no auth and no TLS.

It refuses addresses outside a strict pattern, which prevents command or header injection.
CR/LF are stripped from header values.

Delivery defaults to `log`. The Spring profile `mail` switches to `smtp`, aimed at Mailpit.

Mailpit runs in Compose under the profile `mail`:
- **Image:** `axllent/mailpit:v1.34.1`, pinned by index digest verified against the registry on
  2026-12-06.
- **Limits:** 64 MiB memory.
- **Ports:** published on 127.0.0.1 only.

Tests use an in-process SMTP catcher (`FakeSmtpServer`) that scripts 4xx and 5xx replies per
recipient, so no image is pulled in CI.

### 4. Identity publishes `UserRegistered` through the shared outbox

- **Migration:** identity gains common-messaging and a V2 migration holding the reference outbox
  DDL verbatim.
- **Write:** the event is appended in the registration transaction, so it exists if and only if
  the account does. A repeated registration of the same email creates nothing and emits nothing.
- **Broker permission:** the Phase 0 permissions already allow `identity-service` to publish
  exactly `identity.user-registered`.

### 5. Gateway routes

- **Notification route:** `/api/v1/notifications`.
- **Order-service admin endpoints** (Phase 5): `/api/v1/admin/orders/**` and
  `/api/v1/admin/reconciliation-cases/**`. These had no route; this phase adds one.

## Consequences

- Phase 6 exit criterion (`NotificationMessagingIT`): the same event delivered three times, twice
  at once and once after processing, yields one notification, one `processed_message` row and one
  email.
- While the mail server is held mid-conversation, the database shows the attempt committed and
  claimed, no inbox row, and no session idle in a transaction (`NotificationMessagingIT`).
  `InboxConsumerIT` covers the dispatcher's self-transacted mode: no transaction during the
  handler; a failure leaves no inbox row; a duplicate after success is skipped.
- Other tests cover the following:
  - a transient failure retried by the broker (`SENT` after 3 attempts, one email);
  - a permanent failure parked at once (`FAILED:1`);
  - exhausted retries parked after five deliveries (`FAILED:5`);
  - operator notifications;
  - the in-app fallback;
  - broker permissions for every producer;
  - the API: own notifications only, user tokens only.
- Email bodies are stored with the notification (at most 4,000 characters) so the API can show
  them. Retention is out of scope until Phase 8 runbooks.
