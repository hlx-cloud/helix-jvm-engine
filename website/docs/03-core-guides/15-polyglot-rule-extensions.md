---
id: polyglot-rule-extensions
title: Polyglot Rule Extensions (Python, JS, Ruby)
sidebar_position: 15
---

# Polyglot Rule Extensions (Python, JS, Ruby)

While Helix's native rule grammar covers numeric comparisons, boolean algebra, arithmetic, and `ML(...)` ONNX inference, teams occasionally need to embed domain-specific formulas authored in **Python**, **JavaScript**, or **Ruby** directly inside a rule expression.

Phase 5 adds **sandboxed Truffle guest-language evaluation** through `PolyglotBridge`, `PolyglotContextPool`, `PolyglotExpressionNode`, and `PolyglotScriptScanner`—with strict zero-I/O capability isolation, shared engine JIT caching, and pre-compilation validation in Helix Cortex.

---

## Rule Grammar Syntax

Embed guest-language snippets using the case-insensitive keywords `PYTHON(...)`, `JS(...)`, or `RUBY(...)`. `PolyglotScriptScanner` accepts both **quoted string literals** and **raw balanced-parenthesis scripts**:

```text
# Quoted snippet participating in a numeric guard expression
amount > 100 && PYTHON("amount * 0.1") > 10

# JavaScript calculation
JS("Math.min(amount * 0.05, 250)") <= maxDiscount

# Raw balanced-parenthesis Python expression
PYTHON(sum(x for x in scores)) > 50

# Ruby expression (requires Truffle Ruby runtime on the classpath)
RUBY("amount * 1.15") > threshold
```

Language identifiers are canonicalized by `PolyglotContextPool.normalizeLanguage(String)`:

| Accepted Aliases | Canonical Truffle ID | Default `polyglot-runtimes` Profile |
| :--- | :--- | :--- |
| `python`, `py` | `python` | Included (`python-community`) |
| `js`, `javascript` | `js` | Included (`js-community`) |
| `ruby`, `rb` | `ruby` | Optional (add Truffle Ruby runtime to enable) |

Because `PolyglotExpressionNode` defaults to `double` in static type inference, embedded expressions integrate directly into arithmetic and boolean guard expressions. Any rule containing a `PolyglotExpressionNode` is tagged with metadata `polyglot-extension` and automatically routed to scalar evaluation by `VectorizabilityClassifier`.

---

## Sandboxed Security Model

Every guest script runs through **two independent defense layers** inside `PolyglotBridge` and `PolyglotContextPool`:

```mermaid
flowchart TD
    Script["Guest Script Snippet\n(PYTHON / JS / RUBY)"]
    Static["Layer 1: Static Policy Scanner\n(enforceStaticSandboxPolicy)"]
    Reject["PolyglotSandboxViolationException\n(HTTP 422 in Cortex)"]
    Pool["PolyglotContextPool\n(Shared Truffle Engine, max=4/lang)"]
    Ctx["Sandboxed Context\n• allowAllAccess(false)\n• IOAccess.NONE\n• EnvironmentAccess.NONE\n• HostAccess.NONE / no reflection\n• PolyglotAccess.NONE\n• ResourceLimits statement cap"]
    Watchdog["Timeout Watchdog\n(helix-polyglot-watchdog)"]
    Result["Converted Java Value\n(Return Context to Pool)"]

    Script --> Static
    Static -->|"Forbidden pattern"| Reject
    Static -->|"Allowed"| Pool
    Pool --> Ctx
    Watchdog -. "interrupt / close on timeout" .-> Ctx
    Ctx -->|"Policy / limit breach"| Reject
    Ctx -->|"Success"| Result
```

### Static Policy Denylist (`PolyglotBridge`)

Before a script ever acquires a Truffle `Context`, `enforceStaticSandboxPolicy` rejects dangerous imports and host-escape constructs with `PolyglotSandboxViolationException`:

| Language | Blocked Patterns |
| :--- | :--- |
| **Python** | `import` / `from` of `os`, `subprocess`, `socket`, `ctypes`, `shutil`, `pathlib`, `sys`, `multiprocessing`, `threading`, `pty`, `fcntl`, `signal`, `resource`, `importlib`; `__import__(`, `open(`, `eval(`, `exec(` |
| **JavaScript** | `require(`, `process.`, `child_process`, `Java.type` / `Java.extend` / `Java.from`, `Packages.` |
| **Ruby** | `File.`, `IO.`, `Dir.`, `Socket.`, `TCPSocket.`, `UDPSocket.`, `Process.`, `Kernel.`, `system(`, `exec(`, `spawn(`, `fork(`, `open(` |

### Runtime Capability & Resource Bounds

- **Zero access flags:** `allowAllAccess(false)`, no filesystem or socket I/O, no environment variables, no native access, no host reflection, and no thread or process creation.
- **Statement cap:** `PolyglotContextPool.DEFAULT_STATEMENT_LIMIT = 1_000_000L` enforced via Truffle `ResourceLimits`.
- **Wall-clock timeout:** `PolyglotBridge.DEFAULT_EXECUTION_TIMEOUT = 5s` (configurable per call or via `helix.polyglot.timeout.ms` in Cortex), enforced by a daemon `ScheduledExecutorService` (`helix-polyglot-watchdog`).

---

## Context Pooling & Performance Considerations

Creating a fresh Truffle `Context` on every rule invocation is expensive. `PolyglotContextPool` solves this by:

1. **Sharing one Truffle `Engine`:** Compiled ASTs and Truffle JIT caches are reused across all pooled contexts for a language.
2. **Bounded per-language `ArrayBlockingQueue`:** Pre-warmed contexts are borrowed with a bounded acquire timeout (`DEFAULT_ACQUIRE_TIMEOUT_MS = 5_000L`) and returned in `finally`.
3. **Zero-serialization primitive bindings:** Primitives and numeric arrays are passed through `PolyglotBindings` without JSON encoding/decoding.

### Configuration Properties

| Property | Default | Where Used | Description |
| :--- | :--- | :--- | :--- |
| `helix.polyglot.pool.size` | `4` | Engine (`System.getProperty`) & Cortex | Number of pooled sandboxed `Context` instances per guest language. |
| `helix.polyglot.enabled` | `false` | Helix Cortex | Enables embedded Truffle guest language evaluation in Cortex workers. |
| `helix.polyglot.timeout.ms` | `500` | Helix Cortex | Default execution timeout in milliseconds for polyglot validation. |

---

## Pre-Compilation Validation: `POST /api/v1/polyglot/validate`

Before committing a rule with embedded scripts, validate the snippet through `PolyglotResource` (`ENGINEER`, `ADMIN`):

```bash
curl -s -X POST http://localhost:8080/helix-cortex/api/v1/polyglot/validate \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{
    "language": "python",
    "sourceCode": "21 * 2",
    "timeoutMs": 500
  }'
```

**Valid Response (`200 OK` — `PolyglotValidationResponse`):**

```json
{
  "valid": true,
  "returnType": "Integer",
  "timedOut": false
}
```

**Sandbox Violation (`422 Unprocessable Entity`):**

```json
{
  "valid": false,
  "violation": "Sandbox violation in python script: forbidden pattern 'import os'",
  "timedOut": false
}
```

| HTTP Status | Condition |
| :--- | :--- |
| `200 OK` | Script executed cleanly inside sandbox and timeout limits (`valid: true`, `returnType` populated). |
| `400 Bad Request` | Unsupported language identifier or malformed request payload. |
| `408 Request Timeout` | Execution exceeded the configured timeout (`timedOut: true`). |
| `422 Unprocessable Entity` | Sandbox violation (`PolyglotSandboxViolationException`), syntax error, or guest runtime error. |

---

## Related Documentation

- [AOT Compilation & Polyglot Internals](../architecture-and-internals/aot-compilation-and-polyglot) — Truffle engine architecture and `--initialize-at-run-time` configuration.
- [AST Capability Sandbox](capability-sandbox) — Complementary static security enforcement for native Helix rules.
- [SIMD Batch Rule Evaluation](simd-batch-evaluation) — Why polyglot rules fall back to scalar execution.
- [REST API Reference & Real-Time Telemetry](../helix-cortex/api-and-telemetry#polyglot-script-validation-apiv1polyglotvalidate) — Complete Cortex endpoint table and roles.
