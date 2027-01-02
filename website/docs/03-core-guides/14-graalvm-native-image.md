---
id: graalvm-native-image
title: GraalVM Native Image Distribution
sidebar_position: 14
---

# GraalVM Native Image Distribution

Standard HotSpot JVM execution maximizes peak throughput—especially when paired with C2 JIT compilation and Panama Vector API SIMD instructions—but pays a startup and baseline RSS cost during serverless cold starts or short-lived CLI invocations.

Phase 5 introduces a **dual distribution model** that compiles Helix into a self-contained **GraalVM Native Image** executable (`helix-native`), targeting **sub-10 ms p50 cold-start latency** (verified via `NativeImageStartupBenchmark` and gated in `NativeBinaryIT` at `< 60 ms` across CI runners) and roughly **60% lower idle memory footprint** compared to a warmed HotSpot JVM process.

---

## Dual Distribution Model

```mermaid
flowchart TB
    Source["helix-jvm-engine\n(Java 21 Source)"]

    Source --> JVM["JVM JAR Distribution\n(Default profile)"]
    Source --> Native["GraalVM Native Binaries\n(-Pnative profile)"]

    JVM --> JVMFeat["• Runtime ByteBuddy / ASM compilation\n• Panama Vector API SIMD batching\n• Optional Truffle polyglot runtimes\n• Peak long-running throughput"]

    Native --> LinuxX64["helix-native-linux-amd64\n(ubuntu-latest)"]
    Native --> LinuxArm["helix-native-linux-aarch64\n(ubuntu-24.04-arm)"]
    Native --> DarwinArm["helix-native-darwin-aarch64\n(macos-latest)"]

    LinuxX64 & LinuxArm & DarwinArm --> NativeFeat["• Sub-10 ms p50 CLI cold start\n• SubstrateBytecodeExecutor (AST eval)\n• SimdCapabilityProbe disabled at build time\n• Zero runtime class generation"]
```

| Dimension | JVM JAR (`jvm`) | Native Binary (`native`) |
| :--- | :--- | :--- |
| **Rule Execution** | Dynamic ByteBuddy / ASM bytecode generation | `SubstrateBytecodeExecutor` (AOT-safe `AstEvaluator`) |
| **SIMD Vectorization** | Active via Panama Vector API (`--add-modules=jdk.incubator.vector`) | Disabled at build time by `SimdCapabilityProbe` (symbols pruned) |
| **Startup Latency** | Hundreds of ms (JVM boot + classloading) | **< 10 ms p50** target (`NativeImageStartupBenchmark`) |
| **Best Fit** | High-throughput Cortex clusters, SIMD batches, long-lived services | CLI tooling, FaaS/serverless triggers, fast container scale-to-zero |
| **Artifacts** | Shaded/distribution JAR | `helix-native-linux-amd64`, `helix-native-linux-aarch64`, `helix-native-darwin-aarch64` |

---

## Building with `-Pnative`

Ensure **GraalVM JDK 21** (with `native-image`) is active on `JAVA_HOME` and `PATH`, then build the `engine-core` native executable:

```bash
mvn install -Pnative -DskipTests -pl engine-core -am -B
```

The `-Pnative` Maven profile in `engine-core/pom.xml`:
1. Skips `maven-shade-plugin` so `native-maven-plugin` consumes the clean modular classpath.
2. Runs `native-maven-plugin` (`compile-no-fork` execution) during the `package` phase.
3. Picks up `NativeImageFeature` and the reachability configuration files under `engine-core/src/main/resources/META-INF/native-image/` (`reflect-config.json`, `resource-config.json`, `proxy-config.json`, `jni-config.json`, `serialization-config.json`).

---

## Running & Verifying the Native Binary

Run a rule directly without any JVM installed:

```bash
# Fast cold-start version check
./engine-core/target/helix-native --version

# Evaluate a JSON rule against a JSON context
./engine-core/target/helix-native execute \
  -r rule.json \
  -c context.json \
  -o json
```

To execute the automated cold-start and evaluation integration test (`NativeBinaryIT`):

```bash
mvn test-compile failsafe:integration-test failsafe:verify \
  -pl engine-core -Dit.test=NativeBinaryIT -B
```

`NativeBinaryIT` verifies exit code `0`, checks `minStartupNanos < 60 ms` across 5 `--version` runs (absorbing OS page-in and macOS Gatekeeper first-exec checks), and validates JSON evaluation output within `< 350 ms`.

### CI Matrix

GitHub Actions builds and verifies all three native targets on every push and pull request in `.github/workflows/ci.yml`:

| Matrix Runner | Uploaded Artifact |
| :--- | :--- |
| `ubuntu-latest` | `helix-native-linux-amd64` |
| `ubuntu-24.04-arm` | `helix-native-linux-aarch64` |
| `macos-latest` | `helix-native-darwin-aarch64` |

*(Modular `jline-terminal` + `jline-reader` dependencies are kept separate rather than using monolithic `jline` so `jline-terminal-ffm` is not pulled into `aarch64` GraalVM 21 native builds.)*

---

## Helix Cortex Endpoint: `GET /api/v1/runtime/profile`

`RuntimeProfileResource` exposes an **unauthenticated** introspection endpoint so clients, load balancers, and deployment checks can inspect whether a worker runs in `jvm` or `native` mode:

```bash
curl -s http://localhost:8080/helix-cortex/api/v1/runtime/profile
```

**Response (`200 OK` — `RuntimeProfileResponse`):**

```json
{
  "distribution": "jvm",
  "graalvmVersion": "n/a",
  "polyglotEnabled": true,
  "enabledGuestLanguages": ["js", "python"],
  "jvmVersion": "21.0.5+11-LTS"
}
```

| Field | Type | Description |
| :--- | :--- | :--- |
| `distribution` | `string` | `"native"` when `RuleCompiler.isNativeProfileActive()` is true; otherwise `"jvm"`. |
| `graalvmVersion` | `string` | Detected from `org.graalvm.version`, `java.vendor.version`, or `java.vm.version`; `"n/a"` on standard HotSpot. |
| `polyglotEnabled` | `boolean` | `true` if at least one Truffle guest language runtime is available. |
| `enabledGuestLanguages` | `string[]` | Installed guest language IDs probed among `python`, `js`, and `ruby`. |
| `jvmVersion` | `string` | `java.runtime.version` (fallback `java.version`). |

See [REST API Reference & Real-Time Telemetry](../helix-cortex/api-and-telemetry#runtime-distribution-profile-apiv1runtimeprofile) for deployment notes and `HELIX_DISTRIBUTION` environment configuration.

---

## Related Documentation

- [AOT Compilation & Polyglot Internals](../architecture-and-internals/aot-compilation-and-polyglot) — `NativeImageFeature`, `SubstrateBytecodeExecutor`, reachability metadata, and Truffle engine design.
- [SIMD Batch Rule Evaluation](simd-batch-evaluation) — Running high-throughput vectorized batches on the JVM distribution.
- [Polyglot Rule Extensions](polyglot-rule-extensions) — Guest language execution and pooling behavior.
- [Continuous Benchmarking](../performance-tuning/continuous-benchmarking) — `NativeImageStartupBenchmark` percentile harness (`p50`, `p95`, `p99`).
