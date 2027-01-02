---
id: simd-batch-evaluation
title: SIMD Batch Rule Evaluation
sidebar_position: 13
---

# SIMD Batch Rule Evaluation

When Helix evaluates a single numeric rule across hundreds or thousands of incoming events—such as fraud-velocity checks, credit-limit guards, or dynamic pricing thresholds—row-by-row object dispatch spends more CPU time on loop overhead, virtual dispatch, and cache misses than on arithmetic itself.

Phase 5 adds **hardware-accelerated SIMD batch evaluation** using the Java 21 **Panama Vector API** (`jdk.incubator.vector`) and **Foreign Function & Memory (FFM) API** (`java.lang.foreign`). Eligible rules are transparently transposed into off-heap columnar `MemorySegment` vectors and evaluated across wide CPU vector lanes (typically **4 double-precision lanes** on 256-bit AVX2 or **8 lanes** on 512-bit AVX-512), yielding **4–8x** higher kernel throughput on compute-bound numeric workloads while automatically falling back to scalar evaluation whenever required.

---

## Architecture Overview

```mermaid
flowchart LR
    subgraph Input["Row-Major Input"]
        Batch["ExecutionContext[] Batch"]
    end

    subgraph Routing["BatchDispatcher"]
        Probe["SimdCapabilityProbe\n(SPECIES_PREFERRED / native gate)"]
        Cls["VectorizabilityClassifier\n(AST + @VectorizableRule cache)"]
    end

    subgraph SIMD["SIMD Vectorized Path"]
        Arena["Arena.ofConfined()\n(Deterministic Off-Heap Scope)"]
        Ext["ColumnExtractor\n(MemorySegment per numeric field)"]
        Eval["VectorizedBatchEvaluator\n(DoubleVector + VectorMask + NaN mask)"]
        Tail["Scalar Tail Loop\n[loopBound .. batchSize)"]
    end

    subgraph Scalar["Scalar Fallback Path"]
        Sync["SyncExecutor / AstEvaluator"]
    end

    Batch --> Cls
    Probe --> Cls
    Cls -->|"Eligible + SIMD active + batch >= lanes"| Arena
    Arena --> Ext --> Eval --> Tail --> Out["DispatchResult\n(boolean[], mode=SIMD|SCALAR, nanos)"]
    Cls -->|"Non-vectorizable / native / small batch"| Sync --> Out
```

---

## Vectorizability Classification & Automatic Fallback

Not every rule belongs on a SIMD lane. `BatchDispatcher` consults `VectorizabilityClassifier` (and caches the outcome per class and rule name in `ConcurrentHashMap` for O(1) dispatch):

| Criteria | Routed to SIMD | Routed to Scalar Fallback |
| :--- | :--- | :--- |
| **Operators** | Numeric comparisons (`>`, `<`, `>=`, `<=`, `==`, `!=`), arithmetic (`+`, `-`, `*`, `/`, `%`), logical `&&` / `||` / `!`, unary `-` | Method calls, custom functions, dynamic field lookups |
| **Operand types** | `double` / numeric fields and numeric or boolean literals | Strings, arbitrary objects |
| **Extensions** | None | `OnnxInferenceNode` (`ML(...)`) or `PolyglotExpressionNode` (`PYTHON(...)`, `JS(...)`, `RUBY(...)`) |
| **Compiled rule metadata** | `@VectorizableRule(true)` | `@VectorizableRule(false)` or metadata `polyglot-extension` / `vectorizable=false` |
| **Runtime capability** | JVM mode with `SimdCapabilityProbe.SIMD_CAPABLE` (`laneCount > 1`) | GraalVM native profile (`helix.execution.profile=native`), scalar-only hardware, or forced disable |
| **Batch size** | `batchSize >= laneCount` | Small batches below one vector stride |

When `BatchDispatcher` chooses the fallback path, callers receive the exact same `DispatchResult(boolean[] results, List<ExecutionResult> executionResults, EvaluationMode evaluationMode, long executionTimeNanos)` record with `evaluationMode == EvaluationMode.SCALAR`.

---

## Off-Heap Columnar Layout & Panama Arena Lifecycle

`ColumnExtractor.extract(ExecutionContext[] batch, List<String> fields, Arena arena)` converts a row-major `ExecutionContext[]` batch into an unmodifiable `Map<String, MemorySegment>`—one contiguous, properly aligned `JAVA_DOUBLE` vector per referenced field:

- **Deterministic deallocation:** Allocations happen inside a confined `Arena.ofConfined()` managed with `try-with-resources`, releasing off-heap memory immediately after batch completion without GC pressure.
- **Safe missing-value encoding:** Null contexts, missing keys, and non-numeric values are encoded as `Double.NaN`.
- **NaN-safe mask semantics:** Inside `VectorizedBatchEvaluator`, every vector comparison applies:
  ```java
  VectorMask<Double> nanMask = vLeft.test(VectorOperators.IS_NAN).or(vRight.test(VectorOperators.IS_NAN));
  return compMask.andNot(nanMask);
  ```
  Any lane containing `NaN` evaluates to `false`, preserving Java IEEE-754 comparison semantics across SIMD lanes.
- **Tail handling:** Rows in `[species.loopBound(batchSize), batchSize)` run through `evaluateScalarBoolean(...)`, so arbitrary batch sizes produce exact results with zero out-of-bounds reads.

---

## Runtime Configuration & JVM Flags

Because the Panama Vector API is an incubating module in Java 21, running the JVM distribution requires:

```bash
java --enable-preview --add-modules=jdk.incubator.vector -jar engine-core.jar ...
```

In **Helix Cortex**, SIMD batch evaluation is configured in `META-INF/microprofile-config.properties`:

| Property | Default | Description |
| :--- | :--- | :--- |
| `helix.simd.enabled` | `true` | Enables Panama Vector API SIMD dispatch for vectorizable rules (falls back to scalar if unavailable). |
| `helix.batch.max-batch-size` | `500` | Maximum number of input contexts accepted per batch evaluation request. |

---

## Helix Cortex Endpoint: `GET /api/v1/batch/capabilities`

`BatchEvaluationResource` exposes the worker's SIMD capability metadata and batch evaluation endpoints under `/api/v1/batch` (secured via MicroProfile JWT):

```bash
curl -s -H "Authorization: Bearer $TOKEN" \
  http://localhost:8080/helix-cortex/api/v1/batch/capabilities
```

**Response (`200 OK` — `BatchCapabilitiesResponse`):**

```json
{
  "simdEnabled": true,
  "vectorSpecies": "Species[double, 4, S_256_BIT]",
  "laneCount": 4,
  "batchSizeConfiguration": 500
}
```

| Field | Type | Description |
| :--- | :--- | :--- |
| `simdEnabled` | `boolean` | `true` when hardware SIMD vectorization is supported and active. |
| `vectorSpecies` | `string` | Preferred double vector species name (or `"NONE"` when unavailable). |
| `laneCount` | `int` | Number of double-precision lanes per SIMD vector (e.g., `4` on AVX2, `8` on AVX-512). |
| `batchSizeConfiguration` | `int` | Configured maximum batch size (`helix.batch.max-batch-size`). |

To evaluate a batch of contexts against a compiled rule, call `POST /api/v1/batch/evaluate` (`ENGINEER`, `ADMIN`) with `SIMDBatchRequest` (`ruleName`, optional `ruleVersion`, `contexts`). See [REST API Reference & Real-Time Telemetry](../helix-cortex/api-and-telemetry#hardware-vectorization--batch-api-apiv1batch) for full request/response examples.

---

## Related Documentation

- [Hardware Vectorization Internals](../architecture-and-internals/hardware-vectorization) — AST traversal, Panama Vector API stride loop, and JMH methodology.
- [GraalVM Native Image](graalvm-native-image) — How `SimdCapabilityProbe` disables SIMD at AOT build time.
- [Polyglot Rule Extensions](polyglot-rule-extensions) — Why rules containing embedded scripts automatically route to scalar evaluation.
- [Continuous Benchmarking](../performance-tuning/continuous-benchmarking) — Running `SIMDBatchBenchmark` and `ColumnExtractorBenchmark`.
