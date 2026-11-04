# MongoDB-Backed Job Scheduler (Node.js)

## 1. Overview

This design uses a single Node.js service and one MongoDB instance to process scheduled API synchronization jobs in batches of up to **1,000 records per scheduler run**.

It is intentionally simpler than a Redis- or Kafka-based distributed scheduler. MongoDB is the source of truth for job state, while a cron task periodically claims eligible records and processes them with bounded concurrency.

### Goals

- Process up to 1,000 eligible records per scheduler run.
- Prevent the same record from being processed concurrently by overlapping runs or multiple service instances.
- Retry temporary failures without retrying continuously.
- Recover jobs when the Node.js process crashes during execution.
- Avoid introducing Redis or a message broker before there is a measured need.

### Initial deployment

```text
                 ┌────────────────────────┐
                 │       Node.js API       │
                 │                        │
                 │  Create/update records │
                 └───────────┬────────────┘
                             │
                             ▼
                 ┌────────────────────────┐
                 │        MongoDB         │
                 │                        │
                 │  Sync/job status       │
                 │  Retry metadata        │
                 │  Lease/claim metadata  │
                 └───────────┬────────────┘
                             ▲
                             │ claim / update
                 ┌───────────┴────────────┐
                 │    Cron Scheduler      │
                 │    Every 10 minutes    │
                 │    Maximum 1,000 jobs  │
                 └───────────┬────────────┘
                             │
                             ▼
                 ┌────────────────────────┐
                 │ Bounded Worker Pool    │
                 │ e.g. concurrency = 10  │
                 └───────────┬────────────┘
                             │
                             ▼
                 ┌────────────────────────┐
                 │ External API adapters  │
                 │ GDRFA / ZOHO / ENBD    │
                 └────────────────────────┘
```

## 2. High-level processing flow

1. A business operation creates or updates a synchronization record in MongoDB.
2. The scheduler runs every 10 minutes.
3. It claims up to 1,000 eligible records. A record is eligible when it is pending, or when it failed and its `nextRetryAt` time has arrived.
4. Each claimed record is processed by a bounded worker pool. For example, concurrency `10` means no more than 10 external API calls are in progress at once.
5. The service selects the correct API adapter based on `apiName`.
6. On success, the record is marked `SUCCESS`.
7. On a retryable failure, the record is marked `FAILED` and assigned a future `nextRetryAt`.
8. When the maximum number of attempts is reached, the record is marked `DEAD` for investigation.
9. If the process crashes, records with expired processing leases can be claimed again.

## 3. MongoDB document structure

A practical starting point is one document per application/API synchronization task.

```json
{
  "_id": "ObjectId",
  "applicationId": "APP-10001",
  "apiName": "GDRFA",
  "status": "PENDING",
  "attempts": 0,
  "maxAttempts": 5,
  "nextRetryAt": null,
  "lockedBy": null,
  "lockedUntil": null,
  "claimToken": null,
  "lastError": null,
  "createdAt": "2026-11-04T08:00:00.000Z",
  "updatedAt": "2026-11-04T08:00:00.000Z",
  "lastSyncAt": null
}
```

### Field purpose

| Field | Purpose |
|---|---|
| `applicationId` | Business application/reference ID |
| `apiName` | External integration to invoke |
| `status` | Current synchronization state |
| `attempts` | Number of processing attempts |
| `maxAttempts` | Maximum allowed attempts |
| `nextRetryAt` | Earliest time a failed task can be retried |
| `lockedBy` | Node.js instance/worker that claimed the task |
| `lockedUntil` | Lease expiry time for crash recovery |
| `claimToken` | Unique token for the current claim; protects against stale workers |
| `lastError` | Most recent failure details |
| `lastSyncAt` | Time of the last successful synchronization |

Suggested statuses:

- `PENDING` — waiting for its first execution.
- `PROCESSING` — currently claimed by a worker.
- `FAILED` — failed, but may be retried.
- `SUCCESS` — completed successfully.
- `DEAD` — maximum attempts reached; requires investigation or manual replay.

## 4. Indexes

Create an index that supports finding eligible work efficiently:

```javascript
db.syncJobs.createIndex({
  status: 1,
  nextRetryAt: 1,
  _id: 1
});
```

Create an index for lease recovery:

```javascript
db.syncJobs.createIndex({
  status: 1,
  lockedUntil: 1
});
```

Add a unique index if the business rule allows only one task per application and API:

```javascript
db.syncJobs.createIndex(
  { applicationId: 1, apiName: 1 },
  { unique: true }
);
```

Only add the unique index if repeated synchronization events are represented by updating the same task. If every event must be retained independently, use a separate event/task identifier instead.

## 5. Claiming jobs safely

**Do not** fetch 1,000 records using `find().limit(1000)` and then update them afterward. Another scheduler run could fetch the same records before the updates happen.

A normal `find()` does not reserve documents. Use an atomic single-document claim with `findOneAndUpdate`.

Example using the MongoDB Node.js driver:

```javascript
import { randomUUID } from "node:crypto";

async function claimOneJob(syncJobs, workerId) {
  const now = new Date();
  const claimToken = randomUUID();
  const lockedUntil = new Date(now.getTime() + 2 * 60 * 1000);

  const job = await syncJobs.findOneAndUpdate(
    {
      $or: [
        { status: "PENDING" },
        {
          status: "FAILED",
          nextRetryAt: { $lte: now }
        }
      ],
      attempts: { $lt: 5 }
    },
    {
      $set: {
        status: "PROCESSING",
        lockedBy: workerId,
        lockedUntil,
        claimToken,
        updatedAt: now
      },
      $inc: { attempts: 1 }
    },
    {
      sort: { nextRetryAt: 1, _id: 1 },
      returnDocument: "after"
    }
  );

  return job;
}
```

The exact return shape depends on the MongoDB Node.js driver version. In current driver versions, `findOneAndUpdate` returns the document by default when `includeResultMetadata` is false; configure and handle this consistently in your project.

Claim up to 1,000 jobs by calling this operation repeatedly until no eligible job remains or the limit is reached:

```javascript
async function claimBatch(syncJobs, workerId, limit = 1000) {
  const jobs = [];

  for (let i = 0; i < limit; i++) {
    const job = await claimOneJob(syncJobs, workerId);

    if (!job) {
      break;
    }

    jobs.push(job);
  }

  return jobs;
}
```

Each claim is atomic for its individual document. Concurrent scheduler instances will not successfully claim the same eligible document at the same time, because the first claim changes its status to `PROCESSING`.

This straightforward implementation performs up to 1,000 claim operations. Measure the database overhead before optimizing it. Correctness is more important than reducing claim round trips.

## 6. Bounded worker pool

Do not process all 1,000 jobs using unbounded `Promise.all()`. That could create 1,000 simultaneous external requests and overload your service or the third-party API.

Use a concurrency limit. For example, with the `p-limit` package:

```bash
npm install p-limit
```

```javascript
import pLimit from "p-limit";

async function processBatch(jobs, processJob) {
  const limit = pLimit(10);

  await Promise.all(
    jobs.map(job => limit(() => processJob(job)))
  );
}
```

Start with a conservative concurrency such as `10`, then tune it based on:

- Third-party API rate limits.
- Average API response time.
- Node.js CPU and memory usage.
- MongoDB capacity.
- The required completion window.

## 7. API strategy / adapter selection

Keep integration-specific payload creation and API invocation separate. Select an adapter using `apiName`, rather than putting all integration logic into one large conditional block.

```javascript
const adapters = {
  GDRFA: gdrfaAdapter,
  ZOHO: zohoAdapter,
  ENBD: enbdAdapter
};

async function executeExternalSync(job) {
  const adapter = adapters[job.apiName];

  if (!adapter) {
    throw new Error(`Unsupported API: ${job.apiName}`);
  }

  const payload = await adapter.buildPayload(job);
  return adapter.execute(payload, {
    idempotencyKey: `${job.applicationId}:${job.apiName}`
  });
}
```

Each adapter can expose a consistent interface:

```javascript
const gdrfaAdapter = {
  async buildPayload(job) {
    // Build the GDRFA-specific request payload.
  },

  async execute(payload, options) {
    // Call the GDRFA API.
  }
};
```

## 8. Processing and updating job status

A worker should update the record only if it still owns the current claim. Use the `claimToken` in every completion update. This prevents an old worker from overwriting the result of a newer attempt after its lease has expired.

```javascript
async function processJob(syncJobs, job) {
  const filter = {
    _id: job._id,
    status: "PROCESSING",
    claimToken: job.claimToken
  };

  try {
    await executeExternalSync(job);

    const result = await syncJobs.updateOne(
      filter,
      {
        $set: {
          status: "SUCCESS",
          lastSyncAt: new Date(),
          updatedAt: new Date(),
          lastError: null,
          lockedBy: null,
          lockedUntil: null,
          claimToken: null
        }
      }
    );

    if (result.matchedCount !== 1) {
      // This worker no longer owns the claim.
      // Log and investigate; do not overwrite the newer state.
    }
  } catch (error) {
    const now = new Date();
    const isFinalAttempt = job.attempts >= job.maxAttempts;

    const retryDelayMs = calculateRetryDelay(job.attempts);
    const nextRetryAt = new Date(now.getTime() + retryDelayMs);

    const result = await syncJobs.updateOne(
      filter,
      {
        $set: {
          status: isFinalAttempt ? "DEAD" : "FAILED",
          nextRetryAt: isFinalAttempt ? null : nextRetryAt,
          lastError: String(error.message ?? error).slice(0, 2000),
          updatedAt: now,
          lockedBy: null,
          lockedUntil: null,
          claimToken: null
        }
      }
    );

    if (result.matchedCount !== 1) {
      // The claim expired or was replaced; do not overwrite newer state.
    }
  }
}
```

Example exponential backoff:

```javascript
function calculateRetryDelay(attempt) {
  const baseDelayMs = 30_000; // 30 seconds
  const maxDelayMs = 30 * 60 * 1000; // 30 minutes

  return Math.min(
    baseDelayMs * 2 ** Math.max(0, attempt - 1),
    maxDelayMs
  );
}
```

In production, add jitter to retry delays so that many failed jobs do not retry at exactly the same time. Classify errors: permanent validation/authentication errors may need to go directly to `DEAD`, while timeouts, rate limits, and temporary server errors are usually retryable.

## 9. Scheduler entry point

The scheduler runs every 10 minutes and claims no more than 1,000 records per run.

```javascript
import { randomUUID } from "node:crypto";
import pLimit from "p-limit";

let schedulerRunning = false;

async function runScheduler(syncJobs) {
  // Prevent overlapping runs within this Node.js process.
  if (schedulerRunning) {
    return;
  }

  schedulerRunning = true;

  const workerId = `scheduler-${randomUUID()}`;

  try {
    const jobs = await claimBatch(syncJobs, workerId, 1000);
    const limit = pLimit(10);

    await Promise.all(
      jobs.map(job => limit(() => processJob(syncJobs, job)))
    );
  } finally {
    schedulerRunning = false;
  }
}
```

Register the cron schedule using your preferred scheduler library:

```javascript
import cron from "node-cron";

cron.schedule("*/10 * * * *", () => {
  runScheduler(db.collection("syncJobs")).catch(error => {
    console.error("Scheduler run failed", error);
  });
});
```

The in-process `schedulerRunning` flag prevents overlapping runs in this one Node.js process. It is not a distributed lock. If you run multiple Node.js instances, rely on the atomic MongoDB claims and leases; do not rely on this flag for cross-instance coordination.

## 10. Recovering jobs after a crash

A process may crash after claiming a job, leaving it in `PROCESSING`. Use a lease (`lockedUntil`) so that another scheduler can reclaim it after the lease expires.

A recovery task can move expired processing records back to `FAILED`:

```javascript
async function recoverExpiredJobs(syncJobs) {
  const now = new Date();

  await syncJobs.updateMany(
    {
      status: "PROCESSING",
      lockedUntil: { $lte: now }
    },
    {
      $set: {
        status: "FAILED",
        nextRetryAt: now,
        updatedAt: now,
        lastError: "Processing lease expired"
      },
      $unset: {
        lockedBy: "",
        lockedUntil: "",
        claimToken: ""
      }
    }
  );
}
```

Run recovery before claiming the next batch, or on a separate periodic schedule.

Choose a lease duration longer than the normal API timeout and expected processing time. If jobs can take longer than the lease, implement lease renewal (heartbeat) while processing. Otherwise, a second worker may reclaim a job that is still running.

The claim-token condition on completion updates is essential: if an old worker finishes after another worker has reclaimed the job, the old worker must not update the new attempt's state.

## 11. External API idempotency

There is an important failure scenario:

1. Node.js sends a request to the external API.
2. The external API successfully performs the operation.
3. Node.js crashes before updating MongoDB to `SUCCESS`.
4. The lease expires and the scheduler retries the job.
5. The external API receives the same operation again.

MongoDB alone cannot guarantee exactly-once execution across an external API boundary.

Use a stable idempotency key if the external provider supports it. For example:

```text
applicationId + apiName + operationType
```

The key must remain the same across retries of the same logical operation. If the provider does not support idempotency, check whether it offers a status lookup or duplicate-detection API. Otherwise, design the integration to detect duplicates where possible and accept that a small ambiguity window remains.

## 12. Capacity estimate

Assume:

- Maximum jobs per run: `1,000`
- Worker concurrency: `10`
- Average external API duration: `2 seconds`

Approximate processing time:

```text
Number of waves = 1,000 / 10 = 100
Time per wave   = 2 seconds
Total time      = 100 × 2 = 200 seconds
```

That is approximately **3 minutes 20 seconds**, excluding claim time, database updates, retries, and scheduling overhead.

This is an estimate, not a performance guarantee. Actual throughput depends on API latency, provider rate limits, error rates, MongoDB performance, and Node.js resource limits. Measure with realistic load before deciding the production concurrency.

## 13. Monitoring and operational checks

Track at least:

- Number of `PENDING`, `PROCESSING`, `FAILED`, `SUCCESS`, and `DEAD` jobs.
- Number of jobs claimed and completed per scheduler run.
- Scheduler run duration.
- External API latency and error rate, grouped by `apiName`.
- Retry count and oldest eligible job age.
- Number of expired leases recovered.
- Number of claim-token update mismatches.
- MongoDB query latency and connection-pool saturation.

Alert when:

- A scheduler run fails repeatedly.
- The oldest eligible job exceeds the expected processing window.
- `DEAD` jobs increase unexpectedly.
- Processing leases expire frequently.
- A third-party API starts returning rate-limit or server errors.

Store credentials in environment variables or a secrets manager. Avoid logging access tokens, personal data, or full request payloads.

## 14. Recommended implementation order

1. Create the MongoDB schema and indexes.
2. Implement atomic single-job claiming.
3. Implement the bounded worker pool.
4. Implement the adapter interface for each external API.
5. Implement success, retry, and dead-letter status updates.
6. Add lease recovery and claim-token checks.
7. Add external idempotency or duplicate detection.
8. Add metrics, structured logs, and alerts.
9. Load-test with up to 1,000 records and tune concurrency.

## 15. When should Redis or a message broker be introduced?

Do not add Redis, Kafka, or RabbitMQ just because the batch contains 1,000 records.

Reconsider the architecture when measurements show a real need, for example:

- MongoDB polling or claim operations become a bottleneck.
- Jobs need to be distributed across many independent worker services.
- The system needs much higher throughput or event-driven dispatch.
- Queue buffering and independent scaling of producers and consumers become important.
- Operational requirements demand stronger queue-specific capabilities.

Until then, a MongoDB-backed scheduler is a reasonable and simpler starting point for one Node.js service, one MongoDB instance, and a maximum of 1,000 records per run.

---

## Important design notes

- `findOneAndUpdate` provides atomicity for one document, not for an entire batch.
- Never fetch eligible jobs and update them later as an unprotected two-step claim.
- Do not use unbounded `Promise.all()` for external API calls.
- Do not hold a MongoDB transaction open while waiting for an external API.
- A lease enables recovery; a claim token prevents stale workers from overwriting newer attempts.
- A database status update cannot make an external API call exactly-once. Use provider idempotency support or duplicate detection.
- If one application document contains multiple independent API sync statuses, consider storing each application/API operation as its own job document. This makes retries and status tracking independent per integration.
