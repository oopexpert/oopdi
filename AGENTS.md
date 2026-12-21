# AGENTS.md

## Project Overview

OOPDI (`de.oopexpert.oopdi:oopdi-core`) is a lightweight, reflection-based dependency injection framework for Java 21. Managed beans are wrapped in Byte Buddy subclass proxies; the framework supports four scopes: GLOBAL, THREAD, LOCAL, REQUEST.

## Setup / Build / Test

```powershell
$env:JAVA_HOME = "C:\Daten\Programmierung\environments\jdk-21.0.5+11"
$env:PATH = "$env:JAVA_HOME\bin;C:\Daten\Programmierung\environments\apache-maven-3.9.15\bin;$env:PATH"
cd oopdi
mvn test
```

Test values (env vars, system properties) are injected by the Surefire plugin (see `pom.xml`). Do not rely on the developer machine having these set.

## Code Layout

```
oopdi/                                       ← Maven module root (pom.xml)
oopdi/src/main/java/de/oopexpert/oopdi/      ← framework source
oopdi/src/test/java/de/oopexpert/oopdi/      ← JUnit 5 tests
oopdi/src/test/java/de/oopexpert/teststructure/  ← fixture classes used by tests
Readme.md                                    ← project README
```

Core classes: `OOPDI` (entry point, owns the single `MetadataRepository` instance and, if enabled, `metadata.MetadataWarmup`; explicit `startup(boolean)`/`shutdown()` lifecycle), `Context` (orchestrates instance creation/injection/lifecycle via `InstanceFactory` and `LifecycleProcessor`; owns the `ContainerStatus` state machine), `UninitializedContext` (null object before `startup()`, reports `NOT_STARTED`, neutral `shutdown()`), `GraphValidator` (dry-run startup validation of the reachable bean graph, no instantiation), `ProxyManager` (Byte Buddy proxies via `proxy.ByteBuddyProxyFactory` — generated proxy *classes* are cached globally and shared across containers, per-proxy interception state travels in instance fields via `proxy.ProxiedBeanCarrier`/`ProxyTarget`; REQUEST-scope `ThreadLocal` via `proxy.RequestScopeManager`), `metadata.MetadataRepository`/`ClassMetadata` (single source of truth for a class's primary constructor, field injection points, `@PostConstruct`/`@PreDestroy` methods), `metadata.MetadataMode` (`DISABLED`/`METADATA_ONLY`/`WARMUP_FAIL_FAST`/`WARMUP_LENIENT`, configured via `oopdi.metadata.mode` system property, default `DISABLED`), `metadata.MetadataWarmup`/`WarmupStatus` (background classpath scan that pre-populates the metadata cache when a `WARMUP_*` mode is active), `resolver.DependencyResolutionContext` (public: `getOrCreate` only) / `resolver.InternalResolutionContext` (framework-internal: additionally proxy issuance), `ScopedInstances` (maps `Scope → InstancesState`), `InstancesState` (per-scope instance cache + locks), `ClassesResolver` (delegates classpath scanning to `ClasspathScanner` and filtering to `InjectableFilter`), `Scope` (enum, polymorphic scope selection *and* supplier creation — no switch statements).

## Key Architectural Rules

- Every managed bean is a Byte Buddy subclass proxy; managed classes must not be `final`.
- Scope selection is polymorphic (`Scope` enum) — no switch statements.
- Generated proxy classes are shared across containers (`ByteBuddyProxyFactory` static cache); the cache pins bean classes for the JVM lifetime (documented limitation for hot-redeploy environments).
- Per-class locks allow parallel creation of different beans while serializing creation of the same bean. The shared per-scope instance cache itself (`InstancesState.instances`) is a synchronized insertion-ordered map: different beans in the same scope may be written concurrently under different per-class locks, and `allInstances()`/`allInstancesInReverseCreationOrder()` return defensive snapshots under the map lock (never live views), so concurrent creation and shutdown iteration cannot corrupt the cache or throw `ConcurrentModificationException`.
- `immediate=true` is only valid for GLOBAL scope; it is invalid for THREAD, LOCAL and REQUEST (misconfiguration fails fast with `ImmediateScopeMisconfiguration`).
- Scope state is container-local for every scope — different `OOPDI` instances never share bean instances: GLOBAL/THREAD via the per-container `ScopedInstances`, REQUEST via the per-container `RequestScopeManager` (one instance per container, shared by the interception path in `ProxyManager` and the selection path in `ScopedInstances`; never static); LOCAL trivially (fresh instance per call).
- `OOPDI.validate()` dry-validates the reachable bean graph (no instantiation, no side effects) and aggregates all structural problems into one `InvalidBeanGraph` (standalone dry-run phase); LOCAL beans intentionally have no lifecycle end (call-transient) — no `@PreDestroy` support planned for them.
- Only GLOBAL scoped proxies cache their resolved real object after the first method call (`Scope.createSupplier` via `globalCachingSupplier`); THREAD/LOCAL/REQUEST intentionally re-resolve on every call (THREAD through the canonical per-thread state in `ScopedInstances`).
- Fixed: eligibility validation (`@Injectable` present, non-abstract) now runs before any proxy/real constructor executes (`ProxyManager.proxyIfNotExists(Class, Consumer, Function)` + `Context.validateEligible`), closing the premature-construction gap described in [.github/copilot-instructions.md](.github/copilot-instructions.md).
- Fixed: `ClassesResolver`'s classpath scan loads candidate classes without initializing them (`Class.forName(name, false, loader)`), so classes filtered out afterward (profile mismatch, abstract) never run their static initializers.
- Fixed: `Context.injectField` only opens reflective access (`setAccessible(true)`) for fields that carry an inject annotation, not for every declared field.
- Fixed: the "exactly one constructor" invariant (`MultipleConstructors`) is now validated in exactly one place, `metadata.MetadataRepository`; `proxy.ByteBuddyProxyFactory` no longer duplicates that check itself and asks `MetadataRepository` for the primary constructor instead.
- Fixed: `directConstructionPhase` is save/restore across nested resolutions (not set/reset), so outer chains keep observing direct construction after nested chains finish; outermost completion removes the `ThreadLocal` entry (no pool leak).
- Lifecycle is symmetric and strict: explicit `startup()` (idempotent; `startup(true)` blocks until a background warmup is terminal) before any bean access, `shutdown()` to tear down. Bean access/`validate()` before startup fails fast with `ContainerNotStarted` (no implicit auto-start); `shutdown()` before startup is a neutral no-op. `OOPDI.context` is never `null` (holds the `UninitializedContext` null object until `startup()`); callers probe lifecycle state polymorphically, never `null`.
- Fixed: THREAD scope has no supplier-level `ThreadLocal` cache anymore (it pinned beans for pooled-thread lifetimes); per-thread caching lives canonically in `ScopedInstances`, whose thread states are dropped at shutdown end.
- `ClasspathScanner` keeps the classpath scan cheap: it loads the classes below a package once per scanner (= per container; `ClassesResolver` owns one) and only filters them per resolved type; jar contents are indexed once per file version JVM-wide (`JarIndexKey` with modification time and size); directory scans stay inside the entry they started in (never a new scan over the whole classpath per subpackage); the opt-in scope (`oopdi.scan.packages`, comma-separated packages, or the constructor argument) skips classpath entries that contain none of the packages (entries are selected, not classes). Behavior is pinned in `TestClasspathScanner`; its fixtures are `teststructure/scope/**`.
- Background metadata warmup (`metadata.MetadataMode.WARMUP_FAIL_FAST`/`WARMUP_LENIENT`, opt-in via `oopdi.metadata.mode`, default `DISABLED`): a daemon thread eagerly classpath-scans all `@Injectable` classes and pre-populates `MetadataRepository`'s cache. No retries ("fail is fail"). A single candidate class failing metadata inspection is logged and skipped, not job-fatal; only a failure of the scan itself sets `WarmupStatus.FAILED`. Under `WARMUP_FAIL_FAST` the next `OOPDI.getInstance()`/`getContext()` call after a `FAILED` scan throws `WarmupFailed`; under `WARMUP_LENIENT` it is only logged and the framework keeps working via the pre-existing on-demand (lazy) metadata resolution.
- Shutdown is state-managed (`ContainerStatus`: `NOT_STARTED` → `ACTIVE` → `SHUTTING_DOWN` → `SHUTDOWN`/`FAILED`, single-winner CAS, idempotent, observed via `OOPDI.getStatus()`): a single guard at the top of `Context.getOrCreate` — the sole funnel for all real-object creation — throws `ContainerShutdown` for anything requested after shutdown began (top-level and nested alike). `shutdown()` destroys best-effort in drain-loop passes until no undestroyed instances remain (in-flight chains cannot be aborted and are picked up by later passes), aggregating `@PreDestroy` failures as suppressed exceptions. Failed post-processing (field injection/`@PostConstruct`) compensates via `InstancesState.remove`, so no half-initialized bean stays cached. REQUEST-scoped beans are destroyed at request-chain end (`proxy.RequestScopeManager` intercept `finally`, reverse creation order, same best-effort aggregation; wired via a destroyer `Consumer` set by `Context`); LOCAL beans stay unaffected (call-transient, never cached). Proxy issuance (`getOrCreateProxy`) is framework-internal only (`resolver.InternalResolutionContext`; removed from the public `DependencyResolutionContext`).

Full architecture, concurrency, and lifecycle details: see [.github/copilot-instructions.md](.github/copilot-instructions.md).

## Coding Conventions

- Exactly one constructor per managed class.
- Exactly one `@PostConstruct` and one `@PreDestroy` per class hierarchy (both traverse superclasses); `@PreDestroy` methods take no parameters.
- `@Injectable` is required on every class the framework instantiates.
- `@InjectSet` requires a `hint` (generic type erasure).
- `@InjectVariable defaultValue=""` means "no default".
- `@InjectVariable optional=true` with a missing key injects `null` — impossible for primitive fields, which fail fast with a descriptive `OptionalPrimitiveVariable` (use `defaultValue` or a boxed type instead).
- Error messages are built with `String.formatted()`, never with `+` concatenation (stable standard API — not JEP 430/431 string templates, so no `--enable-preview` needed).
- Failure taxonomy: dedicated `RuntimeException` types per cause — eligibility (`NotInjectableBean`, `AbstractBean`, `NoAccessibleConstructor`), scope config (`ImmediateScopeMisconfiguration`), creation (`BeanInstantiationFailed`, `ConstructorCycle` via `UnderConstruction`, `FieldInjectionFailed`, `NoResolverFound`), variables (`MissingVariable`, `InvalidVariableFormat`, `OptionalPrimitiveVariable`), dry-run aggregate (`InvalidBeanGraph`) — never bare `RuntimeException` or NPE; destruction aggregation throws `DestructionFailed`; lifecycle cardinalities throw `MultipleConstructors`/`MultiplePostConstructMethods`/`MultiplePreDestroyMethods`; lifecycle invocation failures throw `PostConstructInvocationFailed`/`PreDestroyInvocationFailed` (aggregated in `DestructionFailed` at teardown); scan infrastructure failures throw `ClasspathScanFailed`.
- `ClassesResolver.determineRelevantClass` fills its result cache atomically (`computeIfAbsent`): racing first-time resolutions of the same type share one classpath scan.
- API boundary: the public contract is `OOPDI`, the annotations, `DependencyResolutionContext`, the exceptions, and the `MetadataMode`/`ContainerStatus`/`WarmupStatus` enums. Casts to internal types (e.g. `InternalResolutionContext`) and reflective access to framework internals are unsupported territory — developers who bypass the public API this way keep their application consistent themselves. No JPMS enforcement is planned.

## Testing Instructions

- Framework: JUnit Jupiter 5.
- Test classes: `Test*` under `oopdi/src/test/java/de/oopexpert/oopdi/`, one feature per class (e.g. `TestScopeBehavior`, `TestLifecycleHooks`).
- Fixture classes: `Class*` under `oopdi/src/test/java/de/oopexpert/teststructure/`.
- Run all tests with `mvn test` (see Setup above) before considering any change complete.
- JMH benchmarks live under `.../oopdi/benchmark/` (`*Benchmark`, test-scoped JMH 1.37); they never run as part of `mvn test` (naming avoids surefire defaults plus an explicit exclude in `pom.xml`) and are executed manually only.

## Release Process

Releases are versioned via a single manually triggered workflow (`.github/workflows/release-version.yml`, `workflow_dispatch`) that, in one run, commits the version bump directly to `main` (no pull request — repo rules block Actions-created PRs here), builds with Maven, publishes the jar to GitHub Packages (`de.oopexpert.oopdi:oopdi-core`), and creates the GitHub Release. Conventional Commits drive version bumps: `fix:`=patch, `feat:`=minor, `!:`/`BREAKING CHANGE:`=major, other prefixes=no release. Full details in [README.md](README.md#release-process) and [.github/copilot-instructions.md](.github/copilot-instructions.md).

## Commit / PR Guidelines

- One commit per task/change/feature.
- Complete the full implementation (code + tests) before committing.
- Run `mvn test` and confirm all tests pass before committing.
- Commit messages use the imperative mood and explain the *why*, not just the *what*.

## Self-Maintenance

When a change reveals a new verified repository-specific insight (fixed behavior, scope rule, lifecycle constraint, testing rule), update `.github/copilot-instructions.md` and repository memory (`/memories/repo/oopdi.md`) in the same task. Only update this file for structural, build, or workflow changes; keep it concise.
