# UAT deploy checklist — Round 1 (email + approval/status fixes), AUTO-DEPLOY runner

**Read this first.** `.github/workflows/deploy.yml` runs on **every push** to `main` and
`auth/employee-only-login` on a self-hosted runner. A push builds the JAR + frontend, copies them into
`/opt/procurezone`, restarts `procurezone` and reloads nginx. It does **not** back up the database, run
tests, or roll back. Flyway runs inside the app on startup, so the push is also the DB migration (V61).
**Everything marked BEFORE THE PUSH must be done first.** A docs-only push redeploys too.

Commits being deployed (on top of `ca5ed93`): email fix `605451e`, recipient resolver `4d70b87`,
HOD-routing revert + popup removal `c146f98`, "Pending HOD Approval" label `e9605b9`, stabilization log
`08a585a`, mail redirect (see `git log`).

---

## 0. Go / no-go (BEFORE THE PUSH)

| Check | How | Must be |
|---|---|---|
| Runner is the one you expect, and idle | GitHub → Actions: no run in progress. On the server: `systemctl status 'actions.runner.*'` | online, idle |
| Roles on UAT | `SELECT role_id, role_code FROM tbl_roles_master WHERE role_id IN (5,6);` | `5 = Department Head`, `6 = Procurement` — **else STOP** (role 6 is hard-coded in `WorkflowRecipientResolver`) |
| Email templates on UAT | query in §6 | 12 rows, `is_html=1`, `template_status=1` |
| Flyway level | `SELECT version, success FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 3;` | top row `60`, `success=1` |
| Test inbox | a mailbox that **relay 172.16.65.65 accepts mail for** (use an internal NSL address) | known, monitored |

## 1. Database backup (BEFORE THE PUSH)

```bash
sudo mkdir -p /opt/procurezone/backups
mysqldump -u<user> -p --single-transaction --routines --triggers --default-character-set=utf8mb4 \
  seeds_indent | gzip > /opt/procurezone/backups/seeds_indent_$(date +%F_%H%M)_preR1.sql.gz
gzip -t /opt/procurezone/backups/seeds_indent_*_preR1.sql.gz && ls -lh /opt/procurezone/backups/
mysql -u<user> -p seeds_indent -N -e "SELECT COUNT(*) FROM tbl_indent_master; SELECT COUNT(*) FROM tbl_email_log;"   # write both numbers down
```

## 2. Mail safety on the server (BEFORE THE PUSH)

The new code defaults to **redirect ON / fail-closed**: with nothing set, *no mail is sent at all* (every send is
a `FAILED` row "blocked by redirect policy"). To let mail through to the **test inbox only**, set these on the
service. They are read directly from the environment — no change to any yml file is needed.

```bash
sudo systemctl edit procurezone        # opens a drop-in override; add:
#   [Service]
#   Environment="MAIL_REDIRECT_ENABLED=true"
#   Environment="MAIL_REDIRECT_TO=<test-inbox@your-domain>"          # comma-separated for several
#   Environment="SMTP_HOST=172.16.65.65"
#   Environment="SMTP_PORT=25"
# (if `systemctl cat procurezone` shows an EnvironmentFile=, put the same lines in that file instead)
sudo systemctl daemon-reload           # NOT a restart: the old jar keeps running; the runner's restart picks these up
# verify — filtered so secrets in the environment are not printed:
sudo systemctl show procurezone -p Environment | tr ' ' '\n' | grep -E '^(Environment=)?(MAIL_REDIRECT_|SMTP_HOST|SMTP_PORT|SMTP_FROM)'
```

| Variable | UAT value | Notes |
|---|---|---|
| `MAIL_REDIRECT_ENABLED` | `true` (or leave unset) | Only the literal `false` disables the redirect. A typo like `flase` keeps it ON. |
| `MAIL_REDIRECT_TO` | the test inbox(es) | **Required for any mail to flow.** Empty = everything blocked. |
| `SMTP_HOST` / `SMTP_PORT` | `172.16.65.65` / `25` | Set explicitly; do not rely on a default in a file. |
| `SMTP_FROM`, `SMTP_AUTH`, `SMTP_STARTTLS` | defaults (`ezone@nslgroup.co.in`, `false`, `false`) | unchanged |

Rollback artifacts (the pipeline overwrites the jar and wipes the frontend folder):

```bash
sudo cp -a /opt/procurezone/backend/procurezone-backend-0.1.0-SNAPSHOT.jar{,.preR1}
sudo cp -a /opt/procurezone/frontend /opt/procurezone/frontend.preR1
sudo systemctl cat procurezone | grep -E 'ExecStart|WorkingDirectory'    # confirm the unit really runs /opt/procurezone/backend/*.jar
```

## 3. The push, and watching the run

You push (nothing in this repo pushes for you):

```bash
git push origin auth/employee-only-login
```

Watch it: GitHub → **Actions → "Build and Deploy ProcureZone"** (or `gh run watch`, `gh run list --branch auth/employee-only-login -L 3`).
Steps in order: checkout → Java 21 → Node 20 → `mvn package -DskipTests` → `npm ci && npm run build` → copy JAR →
copy frontend → `sudo systemctl restart procurezone` → `sudo systemctl reload nginx` → health check
(`/actuator/health`, 12 × 10 s). On the server:

```bash
tail -f /opt/procurezone/logs/app.log | grep -E "Flyway|DbMigrate|EMAIL-REDIRECT|Email sender|Started Procure|ERROR"
```

If the run goes **red at "Deploy JAR" or "Restart"**, the most likely cause is the runner-permission problem
(`docs/cicd-investigation.md`, reading A; manual `sudo` deploys have been needed since ~July 7): the old build is
still running and nothing changed. Deploy by hand with `sudo cp` / `sudo systemctl restart procurezone`. §2 still applies. A red **health check** means the *new* build is already live but
unhealthy — go to §7.

## 4. Expected startup lines

```
DbMigrate : Migrating schema `seeds_indent` to version "61 - add email log missing columns"
DbMigrate : Successfully applied 1 migration to schema `seeds_indent`, now at version v61
EmailService : [EMAIL-REDIRECT] ENABLED - ALL outgoing mail is redirected to [<test-inbox>]; real To/CC/BCC are NOT sent (they are kept in tbl_email_log). Set MAIL_REDIRECT_ENABLED=false to send to real recipients.     <- WARN
EmailService : Email sender: host=172.16.65.65 port=25 from=ezone@nslgroup.co.in connectTimeout=5000ms readTimeout=10000ms writeTimeout=10000ms
```

Wrong states (fix §2, then restart):
- `[EMAIL-REDIRECT] ENABLED but MAIL_REDIRECT_TO is empty - ALL outgoing mail is BLOCKED ...` → nothing will be delivered (safe, but no test mail).
- `[EMAIL-REDIRECT] DISABLED (MAIL_REDIRECT_ENABLED=false) - mail is sent to the REAL recipients.` → **stop; real users will be mailed.**
- `Email sender: host=` not `172.16.65.65` → `SMTP_HOST` not applied.

## 5. Smoke test (UAT)

1. Log in as a plain User who has a reporting manager (RM). Create an indent and **Submit**.
2. DB — the row must be `SENT` and keep the REAL recipients:
   ```sql
   SELECT log_id, log_template_code, log_status, log_to, log_cc, log_subject, log_triggered_by, LEFT(log_error_message,80) err
   FROM tbl_email_log ORDER BY log_id DESC LIMIT 5;
   -- expect: INDENT_CREATED | SENT | <RM's real address> | NULL | New Indent Pending Approval - <no> | SYSTEM [REDIRECTED] | NULL
   ```
3. **Inbox:** the mail arrives in the **test inbox**, subject `[TEST -> to: <RM address>; cc: -] New Indent Pending Approval - <no>`.
   The RM's own mailbox receives **nothing**.
4. Log in as that RM, **L1-approve**. Expect an `INDENT_L1_APPROVED` row (`log_cc` = the creator) and a mail in the test
   inbox whose subject carries both `to:` and `cc:`; neither the next approver nor the creator receives anything.
5. App log shows one `[EMAIL-REDIRECT] template=... real to=[...] cc=[...] bcc=null -> redirected to [<test-inbox>]` line per mail,
   and `Email sent successfully to: [<test-inbox>]`.
6. Counts: `SELECT log_status, log_template_code, COUNT(*) FROM tbl_email_log GROUP BY 1,2;` — `SENT` rows, no `FAILED`.

## 6. Post-deploy verification (expected results)

```sql
SELECT version, success FROM flyway_schema_history WHERE CAST(version AS UNSIGNED) >= 60;
-- 60 | 1   and   61 | 1       (CAST: a plain  >= '60'  string comparison also matches '7','8','9')
SHOW COLUMNS FROM tbl_email_log LIKE 'log_%';
-- includes  log_template_code varchar(50) YES NULL   and   log_triggered_by varchar(255) YES NULL
SELECT log_status, log_template_code, COUNT(*) FROM tbl_email_log GROUP BY 1,2;
-- empty right after deploy; SENT rows with template codes after the smoke test
SELECT role_id, role_code FROM tbl_roles_master WHERE role_id IN (5,6);
-- 5 Department Head, 6 Procurement
SELECT template_code, template_type, is_html, template_status FROM tbl_email_template
WHERE template_code IN ('INDENT_CREATED','INDENT_L1_APPROVED','INDENT_L1_REJECTED','INDENT_L2_APPROVED',
  'INDENT_L2_REJECTED','INDENT_CANCELLED','INDENT_PROCUREMENT_STATUS_CHANGED','ISSUE_NOTE_CREATED',
  'ISSUE_NOTE_RM_APPROVED','ISSUE_NOTE_RM_REJECTED','ISSUE_NOTE_STORES_REJECTED','ISSUE_NOTE_ISSUED') ORDER BY 1;
-- 12 rows, is_html = 1, template_status = 1        (PO_SENT_TO_VENDOR is NOT seeded: PO mail records a FAILED row, by design)
```

```bash
grep -E "Email sender:|EMAIL-REDIRECT|EMAIL-AUDIT|Unexpected error sending email" /opt/procurezone/logs/app.log
# expect: one "Email sender:" line, the [EMAIL-REDIRECT] startup WARN, per-mail redirect lines; NO [EMAIL-AUDIT] and NO "Unexpected error" lines
```

## 7. Rollback (runner-deployed build)

**Do not "fix forward" with `git revert` + push while the push trigger is live — that is another auto-deploy.** Restore the
saved artifacts on the server:

```bash
sudo systemctl stop procurezone
# (a) FIRST make the old build unable to mail real people — see warning below
sudo cp -a /opt/procurezone/backend/procurezone-backend-0.1.0-SNAPSHOT.jar.preR1 /opt/procurezone/backend/procurezone-backend-0.1.0-SNAPSHOT.jar
sudo rm -rf /opt/procurezone/frontend/* && sudo cp -a /opt/procurezone/frontend.preR1/. /opt/procurezone/frontend/
sudo systemctl start procurezone && sudo systemctl reload nginx
curl -s localhost:8080/actuator/health
```

> **WARNING — rolling back only the jar turns real mail ON.** The pre-Round-1 jar has no redirect. Today it never mails
> anyone because its audit insert fails on the missing columns. With V61's columns present it would log and **send to real
> recipients**. Before starting the old jar do ONE of:
> - **(preferred) restore the exact pre-deploy schema:**
>   ```sql
>   ALTER TABLE tbl_email_log DROP COLUMN log_template_code, DROP COLUMN log_triggered_by;
>   DELETE FROM flyway_schema_history WHERE version = '61';     -- otherwise a later redeploy skips V61 and breaks email again
>   ```
> - or add `Environment="SMTP_HOST=127.0.0.1"` to the override, `daemon-reload` — connection refused, no mail leaves.

Other levers:
- **Stop all mail immediately, no rollback:** remove `MAIL_REDIRECT_TO` from the override, `daemon-reload`, `sudo systemctl restart procurezone`
  → fail-closed: nothing is sent, each attempt is a `FAILED` "blocked by redirect policy" row.
- **Stop further auto-deploys:** GitHub → Actions → the workflow → "…" → **Disable workflow** (do this before any more pushes).
- **Database restore is the last resort** (V61 is additive; the old jar ignores the columns): `gunzip < /opt/procurezone/backups/<file>.sql.gz | mysql -u<user> -p seeds_indent` — loses everything written after the backup.

## 8. When UAT testing is done — enabling real mail (a deliberate, separate step)

Set `MAIL_REDIRECT_ENABLED=false` in the override, `daemon-reload`, restart, and confirm the startup line reads
`[EMAIL-REDIRECT] DISABLED ... REAL recipients`. Tell users first: every workflow event will email them, final-approval mail
now goes to the 5 Procurement (role 6) users with the PDF, and each send can wait up to 5 s if the relay is unreachable.
