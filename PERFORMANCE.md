# Order workflow performance audit

## Original request path

| Layer | Behavior found in the original implementation |
| --- | --- |
| Compose | The Orders screen filtered an in-memory list inside `remember` on text edits. Typing did not read SAF, Markdown, images, or Room. The recent orders popup used the same sorted list. |
| ViewModel | Submitted searches, create, open, refresh and local state snapshots shared an action queue. Startup, resume, login and the foreground timer could each request an import. The expiry poll also loaded the current order's details even when the poll only needed session state. |
| Repository | Exact submit, open and create each imported the entire selected filesystem before checking the relevant order. The repository lock covered that import, publication and derived report generation. Evicting a list summary forced the next snapshot to read and decode all indexed events in the partition. |
| Room | The binary order key used the primary-key index. The case-insensitive fallback used a different comparison and had no matching number index. The existing partition and activity-time index supported recent-order ordering. The device activity UI already used paged Room queries. |
| Storage | Each import enumerated orders and per-device event directories, then read and validated every immutable JSON file. SAF folder lookup enumerated siblings even for known orders. Local order transactions used verified temporary writes and published immutable event JSON before updating Room. |
| Logs and reports | A successful local order action rewrote the complete private activity Markdown and the selected order Markdown before returning. Manual refresh rewrote every order report even if no source events changed. The private audit records themselves were already written durably in Room. |
| Synchronization | The inspected paths use local DataStore, Room, SAF and the private developer filesystem. There are no Microsoft, MSAL or Dataverse clients in the Android app dependencies or local order call paths. |

## Changes and trade-offs

- Submitted order lookup reads the Room index, using the stored spelling first and the indexed ASCII-normalized number for a unique case-insensitive fallback. A miss does no SAF lookup. A newly synchronized order becomes searchable when background or explicit refresh imports it.
- Recent rows read persisted summaries containing status, last employee, latest action and activity time. The status algorithm is unchanged. Local writes update the affected order in the same Room transaction. Imports rebuild summaries only for changed orders. Existing v2 databases backfill summaries in bounded batches when the partition is first displayed. The schema migration preserves event history, queued photos and pending operations.
- Partial matching remains a substring filter over the cached lightweight rows. Its cost scales with the number of indexed orders, independent of the shared folder or number of events. The equality index serves normalized exact lookup, not substring matching.
- Opening a known order verifies or resolves its SAF directory and writes the normal immutable open event. Known SAF references are validated before reuse. Creation checks Room and the individual destination, which also detects an externally created order whose events are not indexed yet.
- Automatic refresh runs without setting the UI action's busy flag. SAF scans read immutable final JSON outside the repository's mutation lock and import results in bounded transactions. A storage-root change invalidates publication of results from the previous root. The foreground polling interval is five minutes, with refresh on startup or login and manual refresh available.
- The affected order report is still written after a committed local action. The private activity log is committed in Room without rewriting its full Markdown on the interactive action path. Administrative operations, manual refresh and export can regenerate the private projection. Manual order refresh writes reports only for orders whose indexed history has changed or whose report write is still pending.

## Measurement method

The audit uses structured debug-only `OrderFlowPerf` records with monotonic microsecond durations and Android asynchronous trace sections. The stage names contain no order numbers, employee names, storage URIs or credentials.

The same synthetic fixture was loaded into a local Android DocumentsProvider accessed through SAF. Its datasets contain 10, 100, 1,000 and 5,000 orders with varied event counts and photo references. Images are minimal fixture files, since the measured order paths should never open photo content. Each dataset starts with a new Room database. The benchmark imports the fixture once, then repeats exact misses, exact opens, direct opens, creates and closes. Details timing includes reading the current order snapshot. Results are specific to the fixture provider and device or emulator configuration.

### Emulator baseline and optimized build

Two samples per repeated action. Each cell shows baseline → optimized. The first list load follows the cold import. The partial probe takes a cached snapshot and checks for a substring. It is separate from end-to-end keyboard-to-frame latency.

| Orders | First Orders list | Partial probe | Exact miss | Exact match and open | Direct open | Create |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 10 | 8.7 ms → 4.1 ms | 2.2 ms → 1.4 ms | 61.2 ms → 1.8 ms | 134.1 ms → 80.1 ms | 116.0 ms → 81.2 ms | 145.5 ms → 96.0 ms |
| 100 | 22.1 ms → 3.2 ms | 1.4 ms → 1.1 ms | 388.8 ms → 1.3 ms | 438.7 ms → 53.4 ms | 484.5 ms → 59.8 ms | 474.4 ms → 56.6 ms |
| 1,000 | 175.4 ms → 6.7 ms | 1.5 ms → 1.5 ms | 4.39 s → 1.9 ms | 4.65 s → 54.0 ms | 5.14 s → 44.6 ms | 5.04 s → 52.3 ms |
| 5,000 | 832.6 ms → 17.2 ms | 2.4 ms → 2.4 ms | 27.55 s → 1.2 ms | 23.76 s → 66.0 ms | 26.32 s → 80.8 ms | 26.26 s → 64.3 ms |

| Orders | Repository initialize | First SAF refresh | Warm SAF refresh | Warm Orders list | Order snapshot | Close |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 10 | 12.9 ms → 25.1 ms | 126.4 ms → 240.5 ms | 80.7 ms → 84.0 ms | 2.7 ms → 1.8 ms | 4.4 ms → 3.6 ms | 53.7 ms → 66.5 ms |
| 100 | 6.6 ms → 5.9 ms | 711.6 ms → 810.6 ms | 495.7 ms → 498.8 ms | 10.8 ms → 1.3 ms | 19.1 ms → 2.3 ms | 51.9 ms → 49.5 ms |
| 1,000 | 8.9 ms → 8.2 ms | 6.70 s → 6.42 s | 4.99 s → 4.38 s | 72.0 ms → 2.6 ms | 143.1 ms → 5.7 ms | 76.4 ms → 41.0 ms |
| 5,000 | 6.6 ms → 6.0 ms | 32.79 s → 34.78 s | 23.34 s → 26.72 s | 406.8 ms → 9.4 ms | 846.3 ms → 20.9 ms | 228.6 ms → 50.5 ms |

At 1,000 orders, the baseline full SAF scan and JSON decode took about 4.5 seconds per open or create. The final Room action commit in those samples took about 2 milliseconds, while the order Markdown took about 36–40 milliseconds. The interactive changes remove the global scan rather than shifting it to another dispatcher. The first full import still has to traverse SAF and validate files, and now also persists summaries. The 5,000-order refresh samples were slower in the optimized run. They occur outside the interactive search and order action path.

### Physical Pixel 4a, Android 13

The same fixture and provider were used on the phone. This comparison uses the first action sample at each size. The 5,000-order comparisons above are emulator measurements.

| Orders | First list | Exact miss | Exact open | Direct open | Create | Order snapshot | Close | First SAF refresh |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 10 | 180.6 ms → 25.7 ms | 784.9 ms → 27.5 ms | 1.22 s → 616.5 ms | 1.19 s → 702.6 ms | 945.5 ms → 487.6 ms | 142.6 ms → 41.6 ms | 541.9 ms → 503.6 ms | 1.35 s → 871.3 ms |
| 100 | 273.6 ms → 25.1 ms | 4.63 s → 25.7 ms | 4.74 s → 486.5 ms | 4.65 s → 454.7 ms | 4.49 s → 527.3 ms | 255.9 ms → 41.0 ms | 395.6 ms → 448.6 ms | 8.34 s → 5.50 s |
| 1,000 | 1.03 s → 42.9 ms | 37.34 s → 21.5 ms | 38.69 s → 507.6 ms | 37.42 s → 500.7 ms | 38.18 s → 434.4 ms | 1.01 s → 109.3 ms | 852.5 ms → 501.1 ms | 74.30 s → 45.80 s |

At 1,000 orders on the Pixel, the isolated partial probe was 19 → 35 ms in one sample. It includes acquiring a warmed repository snapshot. The Compose filter runs over the already-published rows without that snapshot call.

### Startup, index and trace checks

Three cold-process activity launches using `am start -S -W` reached the first displayed activity in a median of 1,019 → 1,002 ms on the Pixel 4a and 730 → 823 ms on the emulator. These launches used the login screen without an active employee. They do not establish a startup speedup. The Orders list and first external import are measured separately above.

A SQLite query-plan check against the exported schema selects the compound partition/normalized-number index for case-insensitive equality. Recent rows use the partition/time index. A substring query can use an index to narrow the partition, but it still has to test the rows in that partition, so the UI filters the lightweight in-memory projection.

Perfetto captured the debug trace sections during a separate emulator regression run. The trace is at `/tmp/orderflow-audit-optimized.pftrace`.
