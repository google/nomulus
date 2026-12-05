# Core Backend Agent Guidelines

Scoped Java/CLI/Console/Model rules for `core/`. Root `GEMINI.md` still
applies.

## CLI Tools, Beam, and `FeatureFlag`

-   **Command-Line Tools:** Use a package-private `@Inject Clock clock;` field
    in `Command` implementations, set `command.clock = fakeClock;` in test
    `@BeforeEach` (base classes like `EppToolCommandTestCase` do this for
    generic command types), and use `TestRegistryToolComponent` for CLI tests
    bridging `main` and `nonprod/test` source sets.
-   **Beam Pipelines:** `Clock` is serializable; pass it through the `DoFn`
    constructor or Dagger provider methods in the pipeline module.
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
    Console `DELETE`. Derive EPP superuser execution from the action type after
    the permission check—never from `user.getUserRoles().isAdmin()`. Pass
    `@Config("registryAdminClientId")`—not sponsoring `registrarId`—to
    `StatelessRequestSessionMetadata` for superuser Console EPP
    (`SUSPEND`/`UNSUSPEND`), and prefix `ConsoleUpdateHistory` descriptions
    with the registrar ID plus `ConsoleUpdateHistory.DESCRIPTION_SEPARATOR`.
-   **Partial JSON Updates and Gson Guards:** For Gson-deserialized partial
    updates, an omitted field is `null` and must preserve the stored value,
    while an explicit `[]` clears it. Check `isJsonObject()`, `isJsonArray()`,
    and `isJsonPrimitive() && getAsJsonPrimitive().isString()` before
    `gson.fromJson` (Gson coerces numbers like `1.2e3` into strings), catch
    `JsonSyntaxException` to return HTTP `400`, reject `null` list entries
    upfront (HTTP `400`), trim/validate formats and size limits, and
    deduplicate inputs before DB writes and `toImmutableMap`. Wire real request
    reads in console action tests via
    `ConsoleActionBaseTestCase.createServletInputStream(...)` and
    `RequestModule`.
-   **Canonical Base64 SHA-256:** Guava `BaseEncoding.base64().omitPadding()`
    accepts non-zero trailing bits; verify `decoded.length == 32` and
    `base64().omitPadding().encode(decoded).equals(input)`.

## Models, JAXB, and Lifecycle Invariants

-   **Model Layering:** Do not add new `google.registry.model` ->
    `google.registry.flows` dependencies; put shared helpers in
    `google.registry.util` (e.g., `DomainNameUtils`).
-   **Nullable `ImmutableObject` Sets:** Back nullable `Set` fields with a
    getter returning `ImmutableSortedSet` (e.g.,
    `nullToEmptyImmutableSortedCopy`) and annotate the field with
    `@GetterDelegate` so `toString`, diffs, and `ModelUtils.getFieldValues()`
    use the getter.
-   **JAXB Optional Attributes:** Leave optional XML attributes with defaults
    (e.g., fee `standard`/`refundable`, driven by `FeeType`) as `Boolean`
    fields set to `null` when equal to the default so JAXB omits them.
-   **Allocation Tokens:** Check single-use semantics with
    `tokenType.isOneTimeUse()`, not comparisons against specific `TokenType`
    values.
-   **Time-Projected Entities (Wall-Clock Caveat):** Core EPP resources
    (`Domain`, `Host`) and `TimedTransitionProperty<V>` schedules (`Tld`,
    `AllocationToken`, `FeatureFlag`) advance state as wall-clock time passes
    (`cloneProjectedAtTime(now)` or `clock.now()`) with no code executing at
    transition boundaries. Never persist a redundant static `state` column on
    `Domain` or `Host`. Derive a total `sealed` state projection from
    `(entity, now)`, centralize mutations through one transitioner, and enforce
    `TimedTransitionProperty` transition graphs at build and
    YAML-deserialization time—never call raw
    `TimedTransitionProperty.fromValueMap(...)` for stateful enums (`TldState`,
    `TokenStatus`).
-   **Valkey / Redis Protostuff Compatibility (`SimplifiedJedisClient`):**
    `Domain`, `Host`, and embedded transfer/grace-period/DS types serialize to
    shared Valkey via Protostuff `RuntimeSchema` without `@Tag` annotations.
    Never add, remove, reorder, or retype non-`transient` fields on
    `UpdateAutoTimestampEntity`, `EppResource`, `DomainBase`, `Domain`,
    `BaseTransferObject`, `DomainTransferData`, `GracePeriodBase`,
    `GracePeriod`, `DomainDsDataBase`, `DomainDsData`, `HostBase`, or `Host`
    without first coordinating a `@Tag` or cache key-prefix migration across
    rolling upgrades.
-   **Async Pipelines and Side-Effect Boundaries:** Do not coordinate
    multi-step cron, Cloud Tasks, Dataflow, or GCS workflows solely through
    `Cursor` rows, GCS prefix scans, and Cloud Tasks retry counts. Persist
    explicit durable job/stage rows with a terminal failure state, return HTTP
    `503` (never `204`) when a Cloud Task must retry, and keep external HTTP,
    email, and task-enqueue side effects outside SERIALIZABLE DB transactions.

## JPQL, CSV, and Logging

-   **JPQL Timestamp Ordering:** Do not append a trailing `domainName ASC`
    tie-breaker when ordering JPQL queries by `creationTime`, `deletionTime`,
    or `modificationTime`.
-   **CSV Output:** Build formats with
    `CSVFormat.DEFAULT.builder().setRecordSeparator('\n').get()` (`build()` is
    deprecated and the default separator is `\r\n`).
-   **Log Injection and `monthly_logs.sql`:** Sanitize `\r`/`\n` to `_` on
    untrusted HTTP paths before logging, and update both
    `src/main/resources/google/registry/reporting/icann/sql/monthly_logs.sql`
    and
    `src/test/resources/google/registry/reporting/icann/monthly_logs_test.sql`
    in lockstep when demoting request logs it filters on.
