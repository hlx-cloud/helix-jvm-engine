---
id: hardware-vectorization
title: Hardware Vectorization Internals
sidebar_position: 7
---

# Hardware Vectorization Internals

This chapter dives into the implementation details behind Helix's Phase 5 SIMD execution engine: the **AST vectorizability classifier**, **Panama Foreign Function & Memory (FFM)** columnar transposition, the **vector stride loop** with IEEE-754 `NaN` lane masking, and the **JMH benchmarking methodology**.

For user-facing usage and Cortex endpoint docs, see [SIMD Batch Rule Evaluation](../core-guides/simd-batch-evaluation).

---

## End-to-End Execution Pipeline

```mermaid
flowchart TD
    AST["Parsed ExpressionNode / RuleNode"]
    VC["VectorizabilityClassifier\n(AstVisitor<Boolean>)"]
    Cache["ConcurrentMap Caches\n(classCache + classificationCache)"]
    Probe["SimdCapabilityProbe\n(static build-time-safe gate)"]
    CE["ColumnExtractor.extract()\n(Arena.ofConfined -> MemorySegment per field)"]
    VBE["VectorizedBatchEvaluator.evaluate()\n(SPECIES_PREFERRED loop)"]
    Tail["evaluateScalarBoolean()\n[loopBound .. batchSize)"]
    Res["boolean[] results -> DispatchResult"]

    AST --> VC --> Cache
    Probe -->|"SIMD_CAPABLE == true"| CE
    Cache -->|"true"| CE
    CE --> VBE --> Tail --> Res
```

---

## 1. `VectorizabilityClassifier` AST Traversal Algorithm

`VectorizabilityClassifier` implements `AstVisitor<Boolean>` to decide whether an arbitrary rule AST can execute purely over contiguous `double` vectors.

1. **Fast O(1) metadata & cache checks (`classify(CompiledRule)`):**
   - Rejects immediately if `compiledRule.getMetadata()` contains `"polyglot-extension"` or `"vectorizable" = "false"`.
   - Checks `classCache` (`ConcurrentMap<Class<?>, Boolean>`), then inspects the `@VectorizableRule` annotation on the compiled rule class, and finally checks `classificationCache` by rule name.
2. **Thread-local schema typing (`classify(ExpressionNode, Map<String, Class<?>>)`):**
   - Stores the declared variable schema in a `ThreadLocal` cleared in `finally` to guarantee safe concurrent classification without allocating a visitor instance per rule.
3. **Recursive AST traversal (`node.accept(this)`):**
   - **Accepted:** numeric literals, boolean literals, numeric variables/field accesses, arithmetic binary ops (`+`, `-`, `*`, `/`, `%`), numeric comparisons (`>`, `<`, `>=`, `<=`, `==`, `!=`), logical operators (`&&`, `||`, `!`), and unary negation (`-`).
   - **Rejected:** `OnnxInferenceNode`, `PolyglotExpressionNode`, `MethodCallNode`, `FunctionCallNode`, non-numeric schema types, or any unexpected exception (fail-closed: returns `false`).

---

## 2. Off-Heap Columnar Transposition (`MemorySegment`)

Traditional row-major `ExecutionContext[]` arrays scatter each field across unrelated heap objects (pointer chasing causes L1/L2 cache misses and blocks auto-vectorization). `ColumnExtractor` transposes the batch into Structure-of-Arrays (SoA) layout using Panama FFM:

- Computes `byteSize = (long) rowCount * ValueLayout.JAVA_DOUBLE.byteSize()` and requests `ValueLayout.JAVA_DOUBLE.byteAlignment()`.
- Allocates one `MemorySegment` per referenced field from the caller's `Arena` (typically `Arena.ofConfined()`).
- Writes row `i` via `segment.setAtIndex(ValueLayout.JAVA_DOUBLE, i, val)`, encoding missing fields, non-numeric values, or `null` contexts as `Double.NaN`.
- Returns an unmodifiable `Map<String, MemorySegment>` preserving field order (`LinkedHashMap`).

---

## 3. Panama Vector API Stride Loop & Mask Compounding

`VectorizedBatchEvaluator` uses `DoubleVector.SPECIES_PREFERRED` by default (4 lanes on 256-bit AVX2, 8 lanes on 512-bit AVX-512), or an explicit `VectorSpecies<Double>` passed to its constructor for testing and tuning:

```text
stride    = species.length()
loopBound = species.loopBound(batchSize)   // largest multiple of stride <= batchSize

// Vectorized SIMD stride loop
for (i = 0; i < loopBound; i += stride):
    mask = evaluateBooleanVector(root, columns, i, species)
    mask.intoArray(results, i)

// Scalar remainder tail loop
for (i = loopBound; i < batchSize; i++):
    results[i] = evaluateScalarBoolean(root, columns, i)
```

- **Comparison & `NaN` masking:** Each comparison loads `DoubleVector` operands from off-heap `MemorySegment` columns (or broadcasts scalar literals via `DoubleVector.broadcast`), computes `vLeft.compare(op, vRight)`, builds `nanMask = vLeft.test(IS_NAN).or(vRight.test(IS_NAN))`, and returns `compMask.andNot(nanMask)`.
- **Compound boolean trees:** Logical `AND`, `OR`, and `NOT` recurse into `VectorMask.and(...)`, `VectorMask.or(...)`, and `VectorMask.not(...)` with zero branches per element.
- **No partial-lane reads:** Because the main loop stops at `species.loopBound(batchSize)` and the scalar tail handles the remaining `< stride` rows, unaligned tail reads never touch memory past the end of any `MemorySegment`.

### Build-Time Safety in AOT Native Builds (`SimdCapabilityProbe`)

Because Panama Vector API and FFM symbols are incompatible with GraalVM Native Image builds, `SimdCapabilityProbe` evaluates `isNativeProfileActive()` (checking `-Dhelix.execution.profile=native` or `org.graalvm.nativeimage.imagecode`). When active, `SIMD_CAPABLE` evaluates to `false` and `PREFERRED_SPECIES` is set to `null`, allowing native-image static analysis to prune vector classes cleanly.

---

## 4. JMH Benchmarking Methodology

Phase 5 benchmarks live under `engine-experiments/src/main/java/com/helix/experiments/benchmarks/`:

| Benchmark Class | What It Measures |
| :--- | :--- |
| `SIMDBatchBenchmark` | Compares pure `VectorizedBatchEvaluator` kernel throughput (`benchmarkSimdVectorizedKernel`), end-to-end `BatchDispatcher` SIMD including `Arena` allocation and transposition (`benchmarkSimdBatch`), and scalar fallback (`benchmarkScalarBatch`) across `@Param({"8", "64", "200", "1000"})`. |
| `ColumnExtractorBenchmark` | Isolates row-major-to-columnar off-heap transposition cost across batch sizes and field counts. |
| `VectorizabilityClassifierBenchmark` | Measures AST classification latency with cold vs. cached lookups. |

Key methodology rules:
1. **Separate kernel from end-to-end dispatch:** Always report both `benchmarkSimdVectorizedKernel` (pre-extracted columns) and `benchmarkSimdBatch` (including `Arena.ofConfined()` + `ColumnExtractor.extract(...)`) so transposition overhead is never hidden.
2. **Pass incubator modules explicitly:** Include `--enable-preview --add-modules=jdk.incubator.vector` when launching JMH.
3. **Use forked runs for sign-off:** While `@Fork(0)` keeps fast local smoke tests (`Phase5SIMDBenchmarkSanityTest`) snappy, run with `-f 3 -wi 5 -i 5 -prof gc` for formal throughput comparisons or CI regression checks.

---

## Related Documentation

- [SIMD Batch Rule Evaluation](../core-guides/simd-batch-evaluation) — Usage guide, configuration, and `GET /api/v1/batch/capabilities`.
- [Continuous Benchmarking](../performance-tuning/continuous-benchmarking) — Automated JMH PR gates and historical baselines.
- [AOT Compilation & Polyglot Internals](aot-compilation-and-polyglot) — Why `SimdCapabilityProbe` turns SIMD off under `-Pnative`.
