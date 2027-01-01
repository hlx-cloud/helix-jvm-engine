---
id: aot-compilation-and-polyglot
title: AOT Compilation & Truffle Polyglot Architecture
sidebar_position: 8
---

# AOT Compilation & Truffle Polyglot Architecture

This chapter covers the internal architecture of Helix's **GraalVM Native Image AOT pipeline** (`NativeImageFeature`, reachability metadata, `SubstrateBytecodeExecutor`) and the **Truffle polyglot runtime integration** (`PolyglotContextPool`, `PolyglotBridge`, `PolyglotScriptScanner`, `PolyglotExpressionNode`).

For user-facing guides, see [GraalVM Native Image](../core-guides/graalvm-native-image) and [Polyglot Rule Extensions](../core-guides/polyglot-rule-extensions).

---

## 1. GraalVM Native Image Build Pipeline

```mermaid
flowchart LR
    Code["Java 21 Bytecode\n(engine-core + deps)"]
    Hints["META-INF/native-image/\n• reflect-config.json\n• resource-config.json\n• proxy-config.json\n• jni-config.json\n• serialization-config.json"]
    Feat["NativeImageFeature\n• duringSetup(): native profile\n• beforeAnalysis(): 11 reflection targets"]
    Probe["SimdCapabilityProbe\n(disables Panama SIMD)"]
    NI["native-maven-plugin\n(compile-no-fork, -Pnative)"]
    Bin["helix-native Binary\n(linux-amd64 / linux-aarch64 / darwin-aarch64)"]

    Code & Hints & Feat & Probe --> NI --> Bin
```

### `NativeImageFeature` Substitutions & Lifecycle Hooks

`com.helix.core.nativeimage.NativeImageFeature` implements `org.graalvm.nativeimage.hosted.Feature` and runs inside the GraalVM image generator:

1. **`duringSetup(DuringSetupAccess)`:**
   - Sets `helix.execution.profile=native` (`RuleCompiler.EXECUTION_PROFILE_PROPERTY`).
   - Sets default `logback.configurationFile=logback-native.xml` if not already specified.
2. **`beforeAnalysis(BeforeAnalysisAccess)`:**
   - Registers **11** core engine types (constructors, declared methods, and declared fields) with `RuntimeReflection`:
     - `com.helix.api.ExecutionContext`, `ExecutionResult`, `Rule`, `CompiledRule`, `RuleEngine`
     - `com.helix.core.parser.RuleSchema`
     - `com.helix.core.batch.BatchDispatcher`, `BatchDispatcher$DispatchResult`, `BatchDispatcher$EvaluationMode`
     - `com.helix.core.nativeimage.SubstrateBytecodeExecutor`, `SubstrateBytecodeExecutor$SubstrateCompiledRule`

### Runtime Initialization & Packaging Hygiene

- **Modular JLine:** `engine-core` uses modular `jline-terminal` + `jline-reader` rather than monolithic `jline`, avoiding `jline-terminal-ffm` breakage on `aarch64` GraalVM 21 builds.
- **Polyglot runtime initialization:** Truffle classes under `org.graalvm.polyglot` are configured for runtime initialization so closed-world analysis never snapshots live engine state into the image heap.
- **Reachability metadata:** Maintained under `engine-core/src/main/resources/META-INF/native-image/` and verified by `NativeImageMetadataTest`.

---

## 2. `SubstrateBytecodeExecutor` Design

GraalVM Substrate VM enforces a **closed-world assumption**: arbitrary runtime class generation (`ClassLoader.defineClass` via ByteBuddy or ASM) is unavailable inside a native executable.

When `RuleCompiler.EXECUTION_PROFILE_PROPERTY` equals `"native"`, Helix substitutes `SubstrateBytecodeExecutor` (implementing `BytecodeGenerator`):

```mermaid
flowchart LR
    Rule["Rule + ExpressionNode AST"]
    Mode{"helix.execution.profile"}
    JVM["ByteBuddy / ASM\nBytecodeGenerator"]
    AOT["SubstrateBytecodeExecutor\n-> SubstrateCompiledRule"]
    Eval["AstEvaluator.evaluate(astRoot)"]
    Res["ExecutionResult\n(value, durationNanos, error)"]

    Rule --> Mode
    Mode -->|"jvm (default)"| JVM --> Res
    Mode -->|"native"| AOT --> Eval --> Res
```

- `generate(Rule, ExpressionNode)` returns a `SubstrateCompiledRule` implementing `CompiledRule` without emitting bytecode or creating classloaders.
- `execute(ExecutionContext)` instantiates an `AstEvaluator(effectiveCtx)`, times evaluation with `System.nanoTime()`, and returns `ExecutionResult.success(...)` or `ExecutionResult.failure(...)`—preserving full API parity with JVM-compiled rules.
- `NativeImageStartupBenchmark` measures real process cold start (`ProcessBuilder.start()` to first stdout byte) over 50 iterations (after one OS page-in warm-up) reporting `p50`, `p95`, and `p99` with a **10 ms p50 threshold**.

---

## 3. Truffle Polyglot Engine Integration

Helix integrates GraalVM Truffle guest languages (`python`, `js`, and optional `ruby`) without leaking Truffle internals into the parser or rule APIs:

| Component | Package | Responsibility |
| :--- | :--- | :--- |
| `PolyglotScriptScanner` | `com.helix.core.parser` | Lexes `PYTHON(...)`, `JS(...)`, `RUBY(...)` with both quoted-string unescaping and raw balanced-parenthesis scanning. |
| `PolyglotExpressionNode` | `com.helix.core.parser.ast` | Immutable AST node holding canonical language id and source; defaults to `double` in static type inference. |
| `PolyglotExecutor` | `com.helix.core.polyglot` | Runtime bridge invoked when evaluating a `PolyglotExpressionNode`. |
| `PolyglotBindings` | `com.helix.core.polyglot` | Maps primitive values and numeric arrays directly into Truffle guest bindings (zero JSON serialization). |
| `PolyglotContextPool` | `com.helix.core.polyglot` | Owns one shared `org.graalvm.polyglot.Engine` (`engine.WarnInterpreterOnly=false`) and one bounded `ArrayBlockingQueue` of sandboxed `Context` instances per language (default size `4`, statement limit `1_000_000L`, acquire timeout `5_000L` ms). |
| `PolyglotBridge` | `com.helix.core.polyglot` | Runs static policy checks, borrows a pooled `Context`, arms the daemon `helix-polyglot-watchdog` timeout timer, evaluates the script, translates sandbox breaches to `PolyglotSandboxViolationException`, and returns the `Context` in `finally`. |

### `polyglot-runtimes` Maven Profile

In `engine-core/pom.xml`, the `polyglot-runtimes` profile is **active by default** and attaches:
- `org.graalvm.polyglot:js-community` (`pom`, `runtime`)
- `org.graalvm.polyglot:python-community` (`pom`, `runtime`)

`PolyglotContextPool.isLanguageAvailable(String)` queries `sharedEngine.getLanguages().containsKey(normalized)`, allowing Helix Cortex's `GET /api/v1/runtime/profile` endpoint to report installed guest languages dynamically without hardcoding them.

### Benchmarking Polyglot Pooling

`PolyglotContextPoolBenchmark` (under `engine-experiments/`) compares context pool borrow/evaluate/return overhead against cold context creation so changes to `helix.polyglot.pool.size` or statement limits can be validated quantitatively.

---

## Related Documentation

- [GraalVM Native Image](../core-guides/graalvm-native-image) — Building with `-Pnative`, running `helix-native`, and CI artifacts.
- [Polyglot Rule Extensions](../core-guides/polyglot-rule-extensions) — Script grammar, security policy, and `POST /api/v1/polyglot/validate`.
- [Hardware Vectorization Internals](hardware-vectorization) — Complementary JVM-only optimization path.
- [Continuous Benchmarking](../performance-tuning/continuous-benchmarking) — JMH setup for `NativeImageStartupBenchmark` and `PolyglotContextPoolBenchmark`.
