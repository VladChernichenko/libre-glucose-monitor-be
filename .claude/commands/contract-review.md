---
description: Audit API contracts between Spring Boot DTOs, iOS/watchOS Swift Codable models, and React TypeScript interfaces.
---

# Cross-Platform API Contract Review

You are conducting a strict contract review across the backend (Spring Boot), mobile/watch (Swift / SwiftUI), and web (React / TypeScript) layers.

## 1. Scope & Discovery
Identify the target scope from `$ARGUMENTS` (if provided, focus on that specific endpoint, feature, or DTO name). Otherwise, inspect recent changes (`git diff main...HEAD`) or all API-facing models:
- **Backend (Spring Boot):** `@RestController` endpoints, Request/Response DTOs (prefer Java `record`), OpenAPI/Swagger specs, and `@RestControllerAdvice` error responses.
- **iOS & watchOS (Swift):** `Codable` structs/enums, networking layer decoders, and `WatchConnectivity` payload models.
- **Web (React / TypeScript):** API client functions, TypeScript interfaces/types for requests, responses, and errors.

## 2. Verification Checklist
Compare the backend DTOs against both Swift and TypeScript models strictly checking for:

1. **Field Parity & Naming:**
   - Missing, renamed, or extra fields between Java DTOs, Swift `CodingKeys` (including `convertFromSnakeCase` mismatches), and TS properties.
   - Numeric fields missing explicit units in their names (e.g., `carbsGrams`, `glucoseMmolL`, `durationSeconds`).
2. **Nullability & Optionality:**
   - Java `@Nullable` / wrapper types (`Integer`, `Boolean`, etc.) vs. non-optional Swift (`Int`) or TS (`number`) properties (guaranteed decoding crash or runtime bug).
   - Java `@NonNull` / primitive types vs. unnecessarily optional client types hiding missing validation.
3. **Dates, Times & Timezones:**
   - Any `LocalDateTime` exposed on the wire without timezone information.
   - Enforce ISO-8601 UTC (`Instant` / `OffsetDateTime`) on the backend and compatible decoding (`ISO8601DateFormatter` with fractional seconds handling) on iOS/Web.
4. **Enums & Extensibility:**
   - Strict Swift `enum` types lacking a fallback case (e.g., `case unknown`) or custom `init(from:)` that would crash `JSONDecoder` when the backend adds a new enum value.
   - String/case mismatches across Java enums, Swift raw values, and TS union types.
5. **Entity Leakage & Business Logic Duplication:**
   - JPA `@Entity` objects returned directly from controllers instead of DTOs.
   - Evidence of duplicated calculations on clients that should come from the backend DTO.
6. **Error Contract Consistency:**
   - Mismatch between backend error payloads (e.g., `ProblemDetail` / `ApiError`) and how iOS/Web parse `400`/`401`/`403`/`422`/`500` responses.
7. **WatchConnectivity Payloads:**
   - Heavy/unfiltered DTOs sent directly to watchOS instead of compact snapshots, or missing handling for offline/unreachable states.

## 3. Output Format
Ignore pure code formatting and style nitpicks. Output your findings as a structured Markdown table sorted by severity:

| Severity | Endpoint / Model | Platform(s) | Issue | How to Fix |
| :--- | :--- | :--- | :--- | :--- |
| **CRITICAL** | ... | Backend ↔ iOS | ... | ... |
| **MAJOR** | ... | Backend ↔ Web | ... | ... |
| **MINOR** | ... | ... | ... | ... |

Severity definitions:
- **CRITICAL**: Decoding crashes, mismatched nullability/types, broken JSON keys, timezone bugs causing wrong data, leaked `@Entity`.
- **MAJOR**: Strict enums without fallback, duplicated business formulas, inconsistent error formats, missing field units.
- **MINOR**: Naming inconsistencies, redundant optionality on guaranteed fields.

End with a **Summary** section listing:
1. Total count of issues by severity (`CRITICAL`, `MAJOR`, `MINOR`).
2. Whether the current contracts are **Safe to merge** or **Blocked**.
3. The top 1–3 concrete actions to resolve first.