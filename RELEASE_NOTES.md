## Helix JVM Engine v2.0.0

Helix is a high-performance JVM rule compilation engine, profiler, and dual-distribution execution platform (HotSpot JVM JAR and GraalVM Native Image) designed for ultra-low latency rule evaluation.

This release consolidates Phases 1 through 5 of the platform on top of the `v1.0.0-SNAPSHOT` foundation.

---

### Release Highlights by Phase

#### Phase 1 - Core Concurrency & Developer Ergonomics
- **Project Loom Virtual-Thread Execution**: Virtual-thread rule executor and structured concurrency support for high-throughput I/O and batch workloads.
- **Native Expression Grammar & AST Parser**: Lightweight recursive expression grammar and AST builder decoupling rule definitions from runtime code generators.
- **Interactive Developer Tooling**: JLine 3 terminal REPL with bytecode disassembler, ASM dynamic debug instrumentation, and frame-stack inspection.
- **Terminal Profiling & Flame Graphs**: Folded stack trace aggregator with Unicode/ASCII flame graph rendering inside the Lanterna TUI panel.
- **Public Engine Entrypoints**: `DefaultRuleEngine`, `DefaultProfiler`, and `HelixEngines` factory APIs.

#### Phase 2 - Clustering & Shared State
- **Distributed L4 Rule Cache**: `DistributedRuleCache` SPI, `BytecodeCodec`, `RuleKeyHasher`, and Redis-backed L4 cache (`L4RedisRuleCache`) with atomic Lua fetch-or-lock scripts.
- **Cluster-Wide Cache Invalidation**: `TieredRuleCache` integration with Redis Pub/Sub invalidation broadcasts across worker nodes.
- **Streaming Rule Pipelines**: `StreamBridge` SPI with LMAX Disruptor ring-buffer engine and `KafkaStreamEngine` featuring partition concurrency and backpressure control.
- **CLI & Benchmarking Support**: Picocli subcommands for cache and streaming operations plus JMH clustering/streaming benchmark suites.

#### Phase 3 - Intelligence & Adaptive Rules
- **In-Process ONNX Runtime Inference**: Embedded `ML(...)` rule grammar support backed by `OnnxSessionPool` for low-latency scoring without external RPC calls.
- **Adaptive AST Optimizer**: Cost-to-failure branch reordering and reinforcement-learning-guided clause optimization.
- **Architecture & Usage Guides**: Docusaurus chapters detailing ML inference pipelines and adaptive AST optimization.

#### Phase 4 - Enterprise Security & Compliance
- **Capability Sandbox SPI**: `CapabilityPolicy`, `TenantTrustLevel`, and `CapabilityViolationException` contracts for multi-tenant isolation.
- **Static AST Policy Enforcement**: `DefaultCapabilityPolicy` whitelist and forbidden-operation checks enforced via `CapabilityPolicyEnforcer` and `SandboxClassLoader`.
- **Security Benchmarks & Documentation**: JMH overhead benchmarks for AST sandboxing and audit hashing alongside dedicated Docusaurus guides for capability sandboxing and cryptographic audit trails.

#### Phase 5 - Hardware Vectorization, GraalVM Native Image & Polyglot
- **Panama Vector API SIMD Batching**: Off-heap columnar transposition via FFM (`ColumnExtractor`, `Arena.ofConfined()`) and hardware-vectorized evaluation (`VectorizedBatchEvaluator`, `VectorizabilityClassifier`, `BatchDispatcher`, `SimdCapabilityProbe`) with automatic IEEE-754 `NaN` masking and scalar fallback.
- **GraalVM Native Image Dual Distribution**: `-Pnative` Maven profile, `NativeImageFeature`, `SubstrateBytecodeExecutor`, reachability metadata under `META-INF/native-image/`, `helix:native-hints` Maven goal, `NativeBinaryIT`, and 3-platform CI matrix (`linux-amd64`, `linux-aarch64`, `darwin-aarch64`).
- **Sandboxed Truffle Polyglot Extensions**: Embedded `PYTHON(...)`, `JS(...)`, and optional `RUBY(...)` rule expressions powered by `PolyglotBridge`, `PolyglotContextPool`, `PolyglotExpressionNode`, and `PolyglotScriptScanner` with zero-I/O capability restrictions, statement limits, and wall-clock timeouts.
- **Phase 5 Benchmarking & Documentation**: JMH suites (`SIMDBatchBenchmark`, `ColumnExtractorBenchmark`, `VectorizabilityClassifierBenchmark`, `NativeImageStartupBenchmark`, `PolyglotContextPoolBenchmark`) and five new Docusaurus technical guides covering SIMD, Native Image, polyglot extensions, vectorization internals, and AOT/Truffle architecture.

#### Governance & Dependency Updates
- Migrated repository coordinates and documentation to the `hlx-cloud` organization.
- Added `CODEOWNERS`, `dependabot.yml`, SPDX Apache-2.0 source headers (tracked in `.git-blame-ignore-revs`), `license-headers` verification, and PR `dependency-review` checks.
- Upgraded `kafka-clients` to `4.2.2`, along with updated `jackson-databind`, `logback-classic`, `jline-reader`, and GitHub Actions workflows.

---

### Distribution Artifacts

| Artifact | Platform / Runtime | Purpose |
| --- | --- | --- |
| `engine-core-1.0.0-SNAPSHOT-bin.zip` | JVM (Java 21) | Full CLI distribution with scripts, examples, and libraries |
| `engine-core-1.0.0-SNAPSHOT.jar` | JVM (Java 21) | Core rule compiler, SIMD batching, polyglot bridge, and executors |
| `engine-agent-1.0.0-SNAPSHOT.jar` | JVM (Java 21) | Instrumentation Java Agent and JMX MBeans |
| `helix-native-linux-amd64` | Linux x86_64 (standalone) | GraalVM AOT native binary |
| `helix-native-linux-aarch64` | Linux ARM64 (standalone) | GraalVM AOT native binary |
| `helix-native-darwin-aarch64` | macOS Apple Silicon (standalone) | GraalVM AOT native binary |

---

### How to Use the Release Packages

#### 1. JVM Distribution ZIP
```bash
unzip engine-core-1.0.0-SNAPSHOT-bin.zip
cd engine-core-1.0.0-SNAPSHOT

# Compile a JSON rule
./scripts/start-helix.sh compile --rule examples/rules/fraud-detection.json --output json

# Execute a rule against an input context
./scripts/start-helix.sh execute --rule examples/rules/credit-approval.json --context examples/rules/sample-context.json --mode async --output json

# Launch the interactive TUI profiler
./scripts/start-helix.sh profile --tui

# Run JVM behavior experiments
./scripts/run-experiment.sh jit
./scripts/run-experiment.sh metaspace
```

*(When running Panama Vector API SIMD batching directly on the JVM, pass `--enable-preview --add-modules=jdk.incubator.vector`.)*

#### 2. Standalone GraalVM Native Binary
```bash
chmod +x helix-native-linux-amd64

# Verify fast cold-start version output
./helix-native-linux-amd64 --version

# Evaluate a rule with zero JVM installation
./helix-native-linux-amd64 execute -r rule.json -c context.json -o json
```

#### 3. Building from Source
```bash
# Standard JVM build & tests (JDK 21)
mvn clean verify -B

# GraalVM Native Image build (GraalVM JDK 21)
mvn install -Pnative -DskipTests -pl engine-core -am -B
```
