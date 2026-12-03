# Console Webapp Agent Guidelines

Scoped Angular/RxJS/Vitest rules for `console-webapp/`. Root `GEMINI.md` still
applies.

## Angular Signals, RxJS, and `GlobalLoader`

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

## Review Calibration

-   **Shared State:** Verify DOM, tab, or route mutual exclusivity before
    flagging shared state (e.g., `isLoading`) across views or tabs.
-   **Nested `@if`:** Never flatten nested `@if (!cond) { @if (...) { ... } }`
    into `@if (cond) { } @else if (...)` with a dummy empty block.
-   **Build & Screenshots:** Avoid over-engineered Gradle checks (`JsonSlurper`
    `angular.json` parsing, `Copy`-to-`Sync` rewrites) and do not block on
    `ConsoleScreenshotTest` golden updates that CI catches cleanly.
