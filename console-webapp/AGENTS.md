# Console Webapp Agent Guidelines

Scoped Angular/RxJS/Vitest rules for `console-webapp/`. Root `GEMINI.md` still
applies.

## Angular Templates, Signals, RxJS, and `GlobalLoader`

-   **Prefer Signal Unions Over `GlobalLoaderService`:** Under zoneless
    `OnPush`, model async/form/modal state with Signal discriminated unions
    (`@switch`) and cancel or bound requests with RxJS `timeout()`,
    `switchMap`, and `takeUntilDestroyed` instead of adding new
    `GlobalLoaderService` usage or `setTimeout()` calls.
-   **`GlobalLoader` Lifecycle:** When maintaining existing `GlobalLoader`
    components, call `startGlobalLoader(this)` before `.subscribe(...)` so
    synchronous `of(...)` mocks do not leak a 10s timer, clear loaders in
    `finalize(() => ...)`, and call `stopGlobalLoader(this)` in `ngOnDestroy()`
    on short-lived components (`GlobalLoaderService` is `providedIn: 'root'`).
-   **RxJS 7 Error Observers on `BackendService`:** Always pass an `error`
    observer (e.g., `{ error: () => {} }` or an error snackbar) to
    `.subscribe()` on `BackendService` calls without `mockData`; otherwise
    RxJS 7+ forwards errors to `reportUnhandledError` (`setTimeout`), failing
    Vitest fake-timer tests. Cover error paths with
    `vi.advanceTimersByTime(10000)`.
-   **Registrar-Scoped `effect()` Keying and Cancellation:** Track
    `registrarService.registrarId()` and reset state unconditionally instead of
    gating on `registrar()` (`computed<Registrar | undefined>`, which re-fires
    on list reloads and yields `undefined` when unmatched). Cancel in-flight
    requests on registrar switch via `onCleanup(() => sub.unsubscribe())` or
    `switchMap` so stale responses cannot act on the wrong registrar.
-   **Nested `@if`:** Never flatten nested `@if (!cond) { @if (...) { ... } }`
    into `@if (cond) { } @else if (...)` with a dummy empty block.

## Simplicity, Reuse, and Test Hygiene

-   **Extract Repeated UI Blocks:** When adding a second or third structurally
    similar UI section (for example, editable string lists), extract a
    standalone component (`input()`/`model()`/`output()`) instead of duplicating
    template markup, styles, or handlers. Prefer separate `<mat-card>` edit
    flows over growing one large form behind a single Edit button.
-   **Unify Inside Touched Files:** Do not introduce parallel duplicate types,
    converters, or methods beside identical existing ones just to keep a diff
    narrow (for example, adding a second `{ value: string }` interface or
    separate add/remove wrappers). Unify in place inside files you are already
    modifying.
-   **Keep Payload Logic in Services:** Normalization, unchanged-field diffing,
    and feature-flag field omission belong in `*.service.ts`, not component
    `save()` handlers.
-   **Avoid Wrapper Types and Signal Mutation:** Track row identity inside child
    components (`FormArray` or local IDs) so parents pass plain arrays (e.g.,
    `string[]`) instead of `{ value: string }` wrappers mutated in place inside
    `signal()` / `linkedSignal()` via `[(ngModel)]`.
-   **Trust `strict: true`:** Do not add runtime null/undefined guards or
    `as unknown as` null-cast tests for states TypeScript already forbids;
    reserve runtime checks for untrusted API boundaries.
-   **Keep Vitest Specs Lean:** Create fresh per-test signals in `beforeEach`
    instead of mutating shared mock signals with `try`/`finally`. Collapse
    repeated scenarios with `it.each` or helpers, unit-test reusable child
    components once in their own spec rather than duplicating DOM flows in the
    parent spec, and prefer accessible queries or `data-testid` over unstyled
    CSS hook classes.
