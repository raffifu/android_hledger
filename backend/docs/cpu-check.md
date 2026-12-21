# Free plan CPU check (Python Worker)

The Workers free plan stops a request after 10 ms of CPU. Waiting on Gmail, D1, KV
or R2 does not count, only Python work does. On 2026-12-12 I timed the Python work
with `backend/tools/bench_parse.py`, in Pyodide 3.14 (the interpreter Python Workers
use) under Node, and in CPython for comparison. Two runs gave these ranges.

| What | Pyodide | CPython |
|---|---|---|
| Parse and classify one small sample mail (1.7 KB) | 1.8 to 2.2 ms | 1.1 ms |
| Parse one large mail (28 KB, heavy inline CSS and tables) | 5.3 to 6.6 ms | 3 ms |
| Render a 300-transaction beancount journal | 1.6 ms | |
| Import the app's domain code | about 300 ms | 30 to 60 ms |

What this means:

- One mail per request fits inside 10 ms; two or more large mails might not.
  So the Worker parses one mail per request (`MAILS_PER_RUN = "1"`). Each new
  mail arrives as its own Pub/Sub push, and the cron every 2 minutes picks up
  any mail a push missed. Mails already stored are skipped before parsing,
  and the Gmail history id only moves on once everything is in.
- Imports run at startup, which has its own 1 s limit, not per request.
- Not measured: FastAPI and Pydantic request handling inside the Worker, and
  real Jago mails. The local Workers runtime (`pywrangler dev`) could not
  download its packages on the build machine, and the CPU limit is only
  enforced once deployed anyway. After deploying, watch CPU time per request
  in the Worker's Metrics tab in the Cloudflare dashboard. If requests come
  close to 10 ms, the options are the Workers Paid plan or moving the parser
  to a JavaScript Worker.
