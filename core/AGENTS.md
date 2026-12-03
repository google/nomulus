# Core Backend Agent Guidelines

Scoped Java/CLI/Console rules for `core/`. Root `GEMINI.md` still applies.

## CLI Tools and `FeatureFlag`

-   **No Pre-Auth DB Queries During Parsing:** Never query Cloud SQL or
    `FeatureFlag` inside JCommander converters or validators before the CLI's
    access-justified (`-r`) database connection initializes.
-   **Deprecated `FeatureFlag` Constants:** Keep deprecated
    `FeatureFlag.FeatureName` enum constants until their rows are deleted from
    every environment.

## Transactions, Console Actions, and Validation

-   **In-Tx Ownership and Console EPP:** Load resources and verify registrar
    ownership inside the mutating `tm().transact(...)` (never pre-load
    outside), using `isSuperuser = false` for missing/deleted resources and
    Console `DELETE`. Reject `null` list entries upfront (HTTP `400`),
    deduplicate inputs before DB writes and `toImmutableMap`, and pass
    `@Config("registryAdminClientId")`—not sponsoring `registrarId`—to
    `StatelessRequestSessionMetadata` for superuser Console EPP
    (`SUSPEND`/`UNSUSPEND`).
-   **Gson Guards and Real Stream Tests:** Check `isJsonObject()`,
    `isJsonArray()`, and `isJsonPrimitive() && getAsJsonPrimitive().isString()`
    before `gson.fromJson` (Gson coerces numbers like `1.2e3` into strings),
    and catch `JsonSyntaxException` to return HTTP `400`. Wire real request
    reads in console action tests via
    `ConsoleActionBaseTestCase.createServletInputStream(...)` and
    `RequestModule`.
-   **Canonical Base64 SHA-256:** Guava `BaseEncoding.base64().omitPadding()`
    accepts non-zero trailing bits; verify `decoded.length == 32` and
    `base64().omitPadding().encode(decoded).equals(input)`.

## JPQL, Logging, and Netty Retries

-   **JPQL Timestamp Ordering:** Do not append a trailing `domainName ASC`
    tie-breaker when ordering JPQL queries by `creationTime`, `deletionTime`,
    or `modificationTime` (nor request one in reviews or tests).
-   **Log Injection and `monthly_logs.sql`:** Sanitize `\r`/`\n` to `_` on
    untrusted HTTP paths before logging, and update
    `reporting/icann/sql/monthly_logs.sql` (and `monthly_logs_test.sql`) in
    lockstep when demoting request logs it filters on.
-   **Netty Retry Buffers:** Call `ByteBufHolder.retainedDuplicate()` (never
    `retain()`) before retryable outbound Netty writes so retries do not share
    a mutated `readerIndex`.
