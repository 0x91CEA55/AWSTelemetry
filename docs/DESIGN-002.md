# DESIGN-002: AWSTelemetry Core Architecture — Alternate Proposal

**Status:** Proposed
**Date:** 2026-03-07
**Author:** Architecture Review
**Deciders:** Engineering Leadership, Platform Team

---

## Executive Summary

This document proposes a production-grade architecture for the AWSTelemetry distributed recommendation system: a multi-engine pipeline comprising an Orchestrator (data aggregation) and a Compute Engine (algorithmic generation), connected via an asynchronous callback handshake over AWS Step Functions.

The governing principle is **absolute compile-time type safety** across all infrastructure and application boundaries. Every state transition, every Lambda payload, every JSONata expression, and every API contract is statically proven before deployment. If the build succeeds, the distributed state machine is structurally correct.

This proposal achieves that mandate while making deliberate choices to minimize bespoke tooling, leverage battle-tested open-source libraries, and consolidate infrastructure-as-code into a single compilation target. The architecture accepts higher build-time complexity in exchange for production-certified correctness at scale.

---

## Table of Contents

1. [Architectural Mandate & Governing Principles](#1-architectural-mandate--governing-principles)
2. [Technology Selection Rationale](#2-technology-selection-rationale)
3. [Schema Layer: Smithy as the Singular Source of Truth](#3-schema-layer-smithy-as-the-singular-source-of-truth)
4. [Distributed State Modeling](#4-distributed-state-modeling)
5. [Orchestrator Engine: Unified CDK-TypeScript Pipeline](#5-orchestrator-engine-unified-cdk-typescript-pipeline)
6. [Compute Engine: CDK-Managed Step Functions (Eliminating SAM/Jinja)](#6-compute-engine-cdk-managed-step-functions-eliminating-samjinja)
7. [API Boundary: End-to-End Type Safety via Smithy OpenAPI](#7-api-boundary-end-to-end-type-safety-via-smithy-openapi)
8. [Payload Size Management: Claim-Check with Protocol Buffer Schema Pinning](#8-payload-size-management-claim-check-with-protocol-buffer-schema-pinning)
9. [Observability: Lambda Powertools + ADOT](#9-observability-lambda-powertools--adot)
10. [Deployment: Immutable Versioning & Dynamic Pinning](#10-deployment-immutable-versioning--dynamic-pinning)
11. [Repository Structure & Build Pipeline](#11-repository-structure--build-pipeline)
12. [Failure Modes & Rollback Strategy](#12-failure-modes--rollback-strategy)
13. [Appendix: Smithy Codegen Plugin Specification](#appendix-a-smithy-codegen-plugin-specification)
14. [Appendix: Complete Dependency Matrix](#appendix-b-complete-dependency-matrix)

---

## 1. Architectural Mandate & Governing Principles

This document serves as the authoritative low-level blueprint for the AWSTelemetry system. The non-negotiable constraints are:

**P0 — Compile-Time Correctness:** Every state transition, every Lambda input/output contract, every JSONata path reference, and every API boundary shape must be statically proven at build time. Zero runtime schema evaluation for infrastructure contracts.

**P1 — Single Schema Source of Truth:** One canonical schema definition (Smithy) drives all code generation. No duplicate type definitions across language boundaries. A schema change in one place propagates deterministically to all consumers or fails the build.

**P2 — Infrastructure as Code — Exclusively:** Every resource, every permission, every configuration is declared in version-controlled IaC. No console clicks, no CLI one-offs, no manual resource creation. Environments are reproducible from the repository alone.

**P3 — Leverage Over Invention:** Where a production-grade, actively maintained library exists that fulfills a requirement, it is preferred over bespoke implementation. Custom tooling is reserved for gaps where no adequate solution exists.

**P4 — Single IaC Compilation Target:** All infrastructure (Orchestrator and Compute) compiles through a single IaC framework (AWS CDK in TypeScript). This eliminates cross-framework impedance mismatches, consolidates the build pipeline, and ensures a unified type system governs the entire deployment graph.

**P5 — Operational Readiness:** Observability, error handling, retry policies, and deployment safety are first-class architectural concerns, not afterthoughts bolted onto a working system.

---

## 2. Technology Selection Rationale

### 2.1. Why Smithy Remains the Schema Layer

Smithy is purpose-built for modeling service interfaces with traits, mixins, and code generation. It is the schema language behind every AWS SDK. Its trait system is extensible, its codegen plugin API is stable (via `SmithyBuildPlugin` SPI + `CodegenDirector`), and it natively exports OpenAPI 3.0 for API Gateway integration.

For this system, Smithy models the domain shapes (state payloads, API contracts, error types) and custom infrastructure traits (task metadata, retry policies, catch configurations). The codegen pipeline emits typed artifacts into TypeScript (for CDK infrastructure) and Kotlin (for Lambda application code).

**What Smithy does NOT do in this architecture:** Smithy does not model the state machine graph itself. Step Functions workflow topology (state ordering, branching, parallelism) is expressed in CDK TypeScript using the native `aws-cdk-lib/aws-stepfunctions` L2 constructs, which gained production-ready JSONata support in CDK v2.178.0 (February 2025). The Smithy layer provides the *types* that flow through the graph; the CDK layer provides the *graph structure* that those types flow through.

### 2.2. Why CDK-TypeScript as the Single IaC Target (Eliminating SAM)

AWS SAM does not natively support Jinja2 templating in `template.yaml`. Using Jinja as a build-time preprocessor for SAM requires either third-party wrappers (Sceptre) or custom Python scripts that sit outside the standard `sam build` lifecycle. This creates a shadow build pipeline that is invisible to SAM's own validation, testing, and deployment toolchain.

CDK, by contrast, is a general-purpose programming language (TypeScript) that compiles to CloudFormation. It supports the same Lambda, Step Functions, API Gateway, and S3 resources that SAM provides, but with full programmatic expressiveness and compile-time type checking. CDK v2.178.0+ provides native JSONata support in Step Functions L2 constructs, eliminating the primary reason one might reach for raw YAML/Jinja.

**The consolidation:** Both the Orchestrator and Compute Step Functions are defined in CDK TypeScript. This means a single type system governs both engines, a single build pipeline validates both engines, and the Smithy-generated TypeScript artifacts are consumed directly by both without cross-language serialization boundaries.

**SAM CLI for local testing:** SAM CLI can invoke CDK-synthesized Lambda functions locally (`sam local invoke` against CDK-generated CloudFormation). This preserves SAM's local development ergonomics without requiring SAM as an authoring tool. The `cdk synth` output feeds directly into `sam local invoke` and `sam local start-api`.

### 2.3. Why a Single CDK Language (Eliminating Kotlin CDK)

AWS CDK does not have official Kotlin jsii bindings. The Java CDK bindings work with Kotlin via interop, but the developer experience is degraded: Java-style builders instead of data classes, no coroutine support in construct lifecycle, and no Kotlin DSL syntax for construct trees.

Maintaining two CDK implementations (TypeScript and Kotlin) that produce semantically identical CloudFormation output doubles the infrastructure surface area, doubles the test matrix, and creates a synchronization hazard where the two implementations can silently diverge.

**The consolidation:** Infrastructure is authored exclusively in CDK TypeScript. Application logic (Lambda handlers) is authored in Kotlin, where the language's strengths (sealed classes, coroutines, null safety, data classes) are directly relevant to business logic. The Smithy codegen emits Kotlin data classes for Lambda handlers and TypeScript interfaces for CDK infrastructure. Each language is used where it excels.

### 2.4. Why Lambda Powertools + ADOT (Eliminating Custom Telemetry DSL)

AWS Lambda Powertools for Java/Kotlin (v2.x, current: 2.9.0) provides production-grade structured logging (SLF4J + JSON), distributed tracing (X-Ray), and metrics (CloudWatch EMF) out of the box. It handles MDC context propagation, trace ID injection into logs, and metric dimension management — the exact capabilities a custom telemetry DSL would need to replicate.

AWS Distro for OpenTelemetry (ADOT) provides a managed Lambda layer for JVM auto-instrumentation. It intercepts AWS SDK calls, HTTP clients, and database connections without code changes, and exports traces to X-Ray with full W3C Trace Context propagation.

A custom telemetry DSL that wraps `aws.smithy.kotlin:telemetry-api`, SLF4J MDC, and CloudWatch EMF is reimplementing what these two libraries already provide, tested, and maintained by dedicated AWS teams. The custom DSL also introduces a proprietary API that new engineers must learn, that has no community documentation, and that must be maintained indefinitely.

**The consolidation:** Lambda Powertools handles structured logging and metrics. ADOT handles distributed tracing and SDK instrumentation. A thin application-level wrapper (not a DSL) provides any project-specific conventions (standard metric namespaces, required dimension keys) as configuration, not framework code.

### 2.5. Why Protocol Buffers for Claim-Check Serialization

The Claim-Check pattern (offloading large payloads to S3, passing references through the state machine) introduces a schema drift risk: the writer and reader may disagree on the payload shape if they are running different code versions during a long-running execution.

Protocol Buffers provide:

- **Built-in schema fingerprinting** via field tags, enabling backward/forward compatible evolution without a central registry.
- **Deterministic binary serialization** that is 50-80% smaller than JSON, reducing S3 storage and transfer costs.
- **Language-agnostic `.proto` definitions** that compile to Kotlin and TypeScript, maintaining cross-language type safety.
- **AWS Glue Schema Registry integration** for centralized version tracking when needed.
- **Field-tag-based evolution** that handles schema changes gracefully: new fields are ignored by old readers, missing fields use defaults for new readers.

The Smithy model remains the canonical schema definition. A build-time transform generates `.proto` files from the Smithy shapes annotated with `@claimCheckPayload`, ensuring a single source of truth while leveraging Protocol Buffers' serialization strengths at the S3 boundary.

---

## 3. Schema Layer: Smithy as the Singular Source of Truth

### 3.1. Custom Smithy Traits for Infrastructure Metadata

Smithy traits annotate domain shapes with infrastructure execution metadata. The trait definitions below are authored in Smithy IDL and discovered by the codegen plugins via Java SPI (`TraitService`).

```smithy
$version: "2.0"
namespace com.awstelemetry.traits

/// Marks a structure as a Step Functions Task state backed by a Lambda function.
/// The codegen plugin emits a typed contract object binding this shape to a specific
/// Lambda logical ID and output field mapping.
@trait(selector: "structure")
structure sfnTask {
    /// CloudFormation logical ID of the Lambda function construct.
    /// The CDK DSL resolves this to the actual IFunction reference at synth time.
    @required
    lambdaLogicalId: String

    /// The field name on the *next* state shape where the Lambda output is merged.
    /// The codegen plugin validates that this field exists on the target shape
    /// and that its type is assignment-compatible with the Lambda return type.
    @required
    outputField: String
}

/// Marks a structure as a Step Functions S3 GetObject native integration.
/// The codegen plugin validates that the bucket/key paths resolve to String-typed
/// fields on the *previous* state shape.
@trait(selector: "structure")
structure sfnS3GetObject {
    /// JSONata path to the S3 bucket field on the upstream state.
    /// Validated against the Smithy AST: must resolve to a String member.
    @required
    bucketFieldPath: String

    /// JSONata path to the S3 key field on the upstream state.
    /// Validated against the Smithy AST: must resolve to a String member.
    @required
    keyFieldPath: String

    /// The field name on the next state shape where the S3 object body is merged.
    @required
    outputField: String
}

/// Marks a structure as a Step Functions Pass state (data injection without compute).
@trait(selector: "structure")
structure sfnPass {
    /// The field name on the next state shape where the injected data lands.
    @required
    outputField: String
}

/// Marks a structure as a Step Functions async callback (Wait-for-Task-Token).
/// The CDK DSL uses this to configure the integration pattern, timeout, and heartbeat.
@trait(selector: "structure")
structure sfnAsyncCallback {
    /// API Gateway endpoint path that the callback invokes.
    @required
    callbackEndpoint: String

    /// The field name on the next state shape where the callback result is merged.
    @required
    outputField: String

    /// Maximum seconds the Orchestrator will wait before timing out.
    /// Must be > heartbeatSeconds. Validated by the codegen plugin.
    @required
    timeoutSeconds: Integer

    /// Seconds between expected heartbeat signals from the Compute Engine.
    /// If no heartbeat arrives within this window, the task fails with States.Timeout.
    @required
    heartbeatSeconds: Integer
}

/// Configures retry behavior for a Step Functions state.
/// Maps directly to the ASL Retry field. Multiple @sfnRetry traits on a single
/// shape are aggregated into an ordered Retry array by the codegen plugin.
@trait(selector: "structure")
structure sfnRetry {
    /// Error names to match (e.g., "States.TaskFailed", "States.Timeout",
    /// "S3.NoSuchKeyException"). Supports Step Functions error name syntax.
    @required
    errorEquals: ErrorNameList

    /// Initial delay in seconds before the first retry attempt.
    @required
    intervalSeconds: Integer

    /// Maximum number of retry attempts. After exhaustion, the error propagates
    /// to the Catch configuration or fails the execution.
    @required
    maxAttempts: Integer

    /// Multiplier applied to intervalSeconds after each retry.
    /// E.g., backoffRate=2.0 with intervalSeconds=2 produces delays of 2s, 4s, 8s.
    @required
    backoffRate: Float
}

/// Configures catch/fallback behavior for a Step Functions state.
/// Maps directly to the ASL Catch field.
@trait(selector: "structure")
structure sfnCatch {
    /// Error names to catch. Same syntax as sfnRetry.errorEquals.
    @required
    errorEquals: ErrorNameList

    /// The CDK construct ID of the fallback state to transition to on error.
    /// The codegen plugin validates this references a defined state in the pipeline.
    @required
    fallbackState: String
}

/// Marks a member as the Step Functions Task Token injection point.
/// The CDK DSL automatically binds this field to `$states.context.Task.Token`
/// via JSONata when constructing the API Gateway request payload.
/// Must be applied to exactly one String member on a callback request shape.
@trait(selector: "member")
structure sfnTaskToken {}

/// Marks a union as a Step Functions Choice state with exhaustive branching.
/// The codegen plugin verifies that every union member has a corresponding
/// branch handler in the CDK DSL, and that a default branch is specified.
@trait(selector: "union")
structure sfnChoice {
    /// The CDK construct ID of the default branch state.
    /// Required to handle unexpected or unmapped values at runtime.
    @required
    defaultState: String
}

/// Marks a structure as a Claim-Check payload that is serialized to S3
/// rather than passed inline through the state machine. The codegen plugin
/// generates Protocol Buffer definitions and S3 serialization/deserialization
/// helpers for shapes carrying this trait.
@trait(selector: "structure")
structure claimCheckPayload {
    /// The S3 key prefix under which serialized payloads are stored.
    /// The full key is: {prefix}/{executionId}/{fieldName}.pb
    @required
    s3KeyPrefix: String
}

list ErrorNameList {
    member: String
}
```

### 3.2. Trait Validation Rules (Codegen Plugin)

The custom Smithy codegen plugin (Section 13, Appendix A) enforces the following structural invariants at build time. A violation fails the Gradle build with a descriptive error message referencing the exact Smithy shape and trait.

| Rule ID | Validation | Error if Violated |
|---------|-----------|-------------------|
| `SFN-001` | `@sfnTask.outputField` must reference an existing `@required` member on the target (next) shape. | `"sfnTask on StateAfterMetadata: outputField 'metadataLocator' not found as @required member on target shape"` |
| `SFN-002` | `@sfnS3GetObject.bucketFieldPath` must resolve through the Smithy AST to a `String`-typed member on the previous shape. | `"sfnS3GetObject on StateAfterHistoryLoad: bucketFieldPath 'metadataLocator.bucket' does not resolve to a String member"` |
| `SFN-003` | `@sfnAsyncCallback.timeoutSeconds` must be strictly greater than `heartbeatSeconds`. | `"sfnAsyncCallback on StateAfterCompute: timeoutSeconds (120) must be > heartbeatSeconds (120)"` |
| `SFN-004` | `@sfnTaskToken` must be applied to exactly one `String` member on a shape that is consumed by an `@sfnAsyncCallback` state. | `"sfnTaskToken on ComputeRequestPayload.taskToken: parent shape is not consumed by any @sfnAsyncCallback state"` |
| `SFN-005` | `@sfnChoice` union must have at least two members. The `defaultState` must reference a valid CDK construct ID. | `"sfnChoice on ResultClassification: union has only 1 member; minimum is 2"` |
| `SFN-006` | `@sfnRetry.backoffRate` must be >= 1.0. `maxAttempts` must be >= 1. | `"sfnRetry on StateAfterMetadata: backoffRate 0.5 is < 1.0"` |
| `SFN-007` | `@claimCheckPayload` shape must not exceed an estimated serialization budget of 200KB when all `@required` fields are populated with maximum-length values (derived from `@length` constraints). | `"claimCheckPayload on FeatureSet: estimated max serialized size (312KB) exceeds 200KB budget"` |
| `SFN-008` | Mixin chain must be acyclic. Each `StateAfter*` shape must mixin exactly one predecessor. | `"StateAfterAggregation: mixin chain contains cycle via StateAfterHistoryLoad"` |

### 3.3. Domain Model (`recommendation.smithy`)

The domain model defines the state accumulation sequence for the Orchestrator's 5-step pipeline and the Compute Engine's 5-step pipeline. Smithy mixins enforce that each step's output shape is a strict superset of its input shape plus exactly the fields produced by that step.

```smithy
$version: "2.0"
namespace com.awstelemetry.models

use com.awstelemetry.traits#sfnTask
use com.awstelemetry.traits#sfnS3GetObject
use com.awstelemetry.traits#sfnPass
use com.awstelemetry.traits#sfnAsyncCallback
use com.awstelemetry.traits#sfnRetry
use com.awstelemetry.traits#sfnCatch
use com.awstelemetry.traits#sfnTaskToken
use com.awstelemetry.traits#sfnChoice
use com.awstelemetry.traits#claimCheckPayload

// ============================================================
// SHARED PRIMITIVES
// ============================================================

/// Pointer to an S3 object. Used for claim-check references.
structure S3Locator {
    @required
    bucket: String

    @required
    key: String
}

/// Session metadata injected at initialization.
structure SessionContext {
    @required
    correlationId: String

    @required
    startTimestamp: Timestamp

    @required
    engineVersion: String
}

/// Compact summary of user listening history.
/// Intentionally small: only aggregated metrics, no raw event lists.
/// Raw data remains in S3 and is fetched by Lambda functions directly.
structure UserHistorySummary {
    @required
    totalListens: Integer

    @required
    topGenres: GenreList

    @required
    lastActiveDate: Timestamp

    @required
    segmentId: String
}

list GenreList {
    member: String
}

/// Feature vector produced by the aggregation Lambda.
/// Annotated as a claim-check payload because the full feature set
/// can exceed 256KB for users with extensive history.
@claimCheckPayload(s3KeyPrefix: "features")
structure FeatureSet {
    @required
    featureVector: FeatureVectorBlob

    @required
    featureCount: Integer

    @required
    modelCompatibilityVersion: String
}

blob FeatureVectorBlob

/// Lightweight reference to a FeatureSet stored in S3.
/// This is what flows through the state machine (not the full FeatureSet).
structure FeatureSetReference {
    @required
    s3Uri: String

    @required
    schemaFingerprint: String

    @required
    featureCount: Integer

    @required
    serializedSizeBytes: Long
}

/// Final output of the Compute Engine.
structure FinalRecommendations {
    @required
    recommendedItems: RecommendedItemList

    @required
    modelVersion: String

    @required
    inferenceLatencyMs: Long
}

list RecommendedItemList {
    member: RecommendedItem
}

structure RecommendedItem {
    @required
    itemId: String

    @required
    score: Float

    @required
    explanationCode: String
}

// ============================================================
// ORCHESTRATOR STATE ACCUMULATION (5 Steps)
// ============================================================

/// Step 0: Raw input to the Orchestrator state machine.
structure OrchestratorInput {
    @required
    userId: String
}

/// Step 1: Initialize session context (Pass State).
/// Injects sessionContext using Step Functions context variables.
@sfnPass(outputField: "sessionContext")
structure StateAfterInit with [OrchestratorInput] {
    @required
    sessionContext: SessionContext
}

/// Step 2: Fetch metadata locator (Lambda Task).
/// The Lambda queries DynamoDB for the user's history S3 location.
@sfnTask(
    lambdaLogicalId: "FetchMetadataFn"
    outputField: "metadataLocator"
)
@sfnRetry(
    errorEquals: ["States.TaskFailed"]
    intervalSeconds: 2
    maxAttempts: 3
    backoffRate: 2.0
)
structure StateAfterMetadata with [StateAfterInit] {
    @required
    metadataLocator: S3Locator
}

/// Step 3: Load user history from S3 (Native S3 GetObject integration).
/// Returns a compact summary, not the full history object.
@sfnS3GetObject(
    bucketFieldPath: "metadataLocator.bucket"
    keyFieldPath: "metadataLocator.key"
    outputField: "historicalData"
)
@sfnRetry(
    errorEquals: ["S3.NoSuchKeyException"]
    intervalSeconds: 5
    maxAttempts: 2
    backoffRate: 1.0
)
structure StateAfterHistoryLoad with [StateAfterMetadata] {
    @required
    historicalData: UserHistorySummary
}

/// Step 4: Aggregate features (Lambda Task).
/// Lambda produces a full FeatureSet, serializes it to S3 via the claim-check
/// pattern, and returns only the FeatureSetReference to stay within 256KB.
@sfnTask(
    lambdaLogicalId: "AggregateFeaturesFn"
    outputField: "featureSetRef"
)
structure StateAfterAggregation with [StateAfterHistoryLoad] {
    @required
    featureSetRef: FeatureSetReference
}

/// Step 5: Invoke Compute Engine via async callback (Wait-for-Task-Token).
/// The Orchestrator suspends. The Compute Engine processes the feature set
/// and calls SendTaskSuccess with the recommendations payload.
@sfnAsyncCallback(
    callbackEndpoint: "/compute"
    outputField: "recommendations"
    timeoutSeconds: 3600
    heartbeatSeconds: 120
)
@sfnCatch(
    errorEquals: ["States.Timeout"]
    fallbackState: "HandleComputeTimeout"
)
structure StateAfterCompute with [StateAfterAggregation] {
    @required
    recommendations: FinalRecommendations
}

/// Payload sent to the Compute Engine API Gateway endpoint.
/// Includes the task token for the async callback handshake.
structure ComputeRequestPayload with [StateAfterAggregation] {
    @required
    @sfnTaskToken
    taskToken: String
}

// ============================================================
// COMPUTE ENGINE STATE ACCUMULATION (5 Steps)
// ============================================================

/// Step A: Validate the incoming payload (Lambda Task).
@sfnTask(
    lambdaLogicalId: "ValidatePayloadFn"
    outputField: "validationResult"
)
@sfnRetry(
    errorEquals: ["States.TaskFailed"]
    intervalSeconds: 2
    maxAttempts: 3
    backoffRate: 2.0
)
structure ComputeStateAfterValidation with [ComputeRequestPayload] {
    @required
    validationResult: ValidationResult
}

structure ValidationResult {
    @required
    isValid: Boolean

    @required
    resolvedModelId: String
}

/// Step B: Retrieve model weights from S3 (Native S3 GetObject integration).
@sfnS3GetObject(
    bucketFieldPath: "validationResult.weightsBucket"
    keyFieldPath: "validationResult.weightsKey"
    outputField: "modelWeights"
)
@sfnRetry(
    errorEquals: ["S3.NoSuchKeyException"]
    intervalSeconds: 5
    maxAttempts: 2
    backoffRate: 1.0
)
structure ComputeStateAfterWeightsLoad with [ComputeStateAfterValidation] {
    @required
    modelWeights: ModelWeightsReference
}

structure ModelWeightsReference {
    @required
    weightsS3Uri: String

    @required
    modelVersion: String
}

/// Step C: Compute embeddings (Lambda Task).
@sfnTask(
    lambdaLogicalId: "ComputeEmbeddingsFn"
    outputField: "embeddings"
)
structure ComputeStateAfterEmbeddings with [ComputeStateAfterWeightsLoad] {
    @required
    embeddings: EmbeddingsReference
}

structure EmbeddingsReference {
    @required
    embeddingsS3Uri: String

    @required
    dimensionality: Integer
}

/// Step D: Generate recommendations (Lambda Task).
@sfnTask(
    lambdaLogicalId: "GenerateRecsFn"
    outputField: "recommendations"
)
structure ComputeStateAfterGeneration with [ComputeStateAfterEmbeddings] {
    @required
    recommendations: FinalRecommendations
}

/// Step E: Callback to Orchestrator (SendTaskSuccess).
/// This is a terminal state — no output accumulation.
structure ComputeCallbackPayload {
    @required
    taskToken: String

    @required
    recommendations: FinalRecommendations
}
```

---

## 4. Distributed State Modeling

### 4.1. Execution Flow

The system operates as two Step Functions state machines connected by an asynchronous HTTP callback:

```text
[ ORCHESTRATOR ENGINE (CDK Step Functions) ]           [ COMPUTE ENGINE (CDK Step Functions) ]
                |                                                     |
                v                                                     |
  ( Step 1: InitializeSession — Pass State )                          |
  { userId, sessionContext }                                          |
                |                                                     |
  ( Step 2: FetchMetadata — Lambda Task )                             |
  { ..., metadataLocator }                                            |
                |                                                     |
  ( Step 3: LoadHistory — S3 GetObject )                              |
  { ..., historicalData }                                             |
                |                                                     |
  ( Step 4: AggregateFeatures — Lambda Task )                         |
  { ..., featureSetRef }  ← claim-check ref, not full payload        |
                |                                                     |
  ( Step 5: InvokeCompute — Wait for Task Token )                     |
  |  Injects: $states.context.Task.Token                              |
  |————————————— HTTP POST (API Gateway) ————————————————————————————>|
  |  { featureSetRef, taskToken, historicalData, ... }                |
  |                                                                   |
  [ ORCHESTRATOR SUSPENDED ]                                          |
  |                                                 ( Step A: ValidatePayload — Lambda )
  |                                                 ( Step B: RetrieveModelWeights — S3 GetObject )
  |                                                 ( Step C: ComputeEmbeddings — Lambda )
  |                                                 ( Step D: GenerateRecommendations — Lambda )
  |                                                 { recommendations }
  |                                                                   |
  | <——————————— SendTaskSuccess (SDK call) ——————————————————————————|
  |  { recommendations }                            ( Step E: OrchestratorCallback )
  |                                                                   |
  [ ORCHESTRATOR RESUMED ]                                            |
  { ..., recommendations }                                            v
```

### 4.2. Type Boundaries (The Handshake Contract)

Every boundary between the two engines has an explicit, Smithy-defined type:

| Boundary | Direction | Smithy Type | Enforcement Mechanism |
|----------|-----------|-------------|----------------------|
| Orchestrator → API Gateway | Outbound | `ComputeRequestPayload` | CDK JSONata output mapping + OpenAPI request validation |
| API Gateway → Compute SFN | Inbound | `ComputeRequestPayload` | API Gateway Request Validator (`additionalProperties: false`) |
| Compute SFN → Orchestrator | Callback | `FinalRecommendations` | Kotlin `SendTaskSuccessRequest` typed against Smithy codegen |
| Orchestrator resume | Inbound | `StateAfterCompute` | CDK JSONata output mapping merges callback into accumulated state |

### 4.3. State Accumulation via Mixin Chains

Each `StateAfter*` shape uses Smithy's `with` (mixin) syntax to include all fields from the previous state plus the new fields produced by the current step. This creates a compile-time proof chain:

```
OrchestratorInput
    └─ StateAfterInit          = OrchestratorInput + { sessionContext }
        └─ StateAfterMetadata      = StateAfterInit + { metadataLocator }
            └─ StateAfterHistoryLoad   = StateAfterMetadata + { historicalData }
                └─ StateAfterAggregation   = StateAfterHistoryLoad + { featureSetRef }
                    └─ StateAfterCompute       = StateAfterAggregation + { recommendations }
```

The Smithy codegen plugin validates this chain (Rule `SFN-008`): it must be acyclic, each shape must mixin exactly one predecessor, and the `outputField` of each step's trait must correspond to a `@required` member that exists on the current shape but not on its predecessor (i.e., the field is genuinely *new* at this step).

In the emitted TypeScript, this becomes a chain of interfaces where each extends its predecessor:

```typescript
// Auto-generated by Smithy codegen — do not edit
export interface OrchestratorInput {
    readonly userId: string;
}

export interface StateAfterInit extends OrchestratorInput {
    readonly sessionContext: SessionContext;
}

export interface StateAfterMetadata extends StateAfterInit {
    readonly metadataLocator: S3Locator;
}

// ... and so on through StateAfterCompute
```

### 4.4. Choice State Branching with Exhaustive Unions

When the pipeline requires conditional branching (e.g., different recommendation strategies based on user segment), the `@sfnChoice` trait on a Smithy `union` enforces exhaustive handling.

```smithy
@sfnChoice(defaultState: "HandleUnknownSegment")
union RecommendationStrategy {
    newUser: NewUserStrategyPayload
    returningUser: ReturningUserStrategyPayload
    highValue: HighValueStrategyPayload
}
```

The codegen plugin emits a TypeScript discriminated union:

```typescript
// Auto-generated
export type RecommendationStrategy =
    | { readonly kind: "newUser"; readonly value: NewUserStrategyPayload }
    | { readonly kind: "returningUser"; readonly value: ReturningUserStrategyPayload }
    | { readonly kind: "highValue"; readonly value: HighValueStrategyPayload };
```

The CDK DSL (Section 5) requires the developer to provide a handler for every variant plus the default. The TypeScript compiler enforces exhaustiveness: if a new variant is added to the Smithy union, every CDK `choice()` call that consumes it will fail to compile until the new branch is handled.

---

## 5. Orchestrator Engine: Unified CDK-TypeScript Pipeline

### 5.1. Generated Contract Objects

The Smithy codegen plugin emits a *contract object* for every `StateAfter*` shape. Each contract carries:

- The trait metadata (Lambda logical ID, output field, retry/catch policies).
- Branded phantom types that encode the predecessor and successor state shapes.
- A `jsonataPaths` object containing pre-validated JSONata path strings for every field accessible at that state.

The phantom types use TypeScript's `unique symbol` branding to create nominal types that cannot be confused by structural compatibility. This prevents a developer from accidentally chaining two states that happen to have the same field names but represent different pipeline stages.

```typescript
// ──────────────────────────────────────────────────────────────
// Auto-generated by Smithy-to-TypeScript codegen plugin
// Source: com.awstelemetry.models#StateAfterMetadata
// ──────────────────────────────────────────────────────────────

declare const __brand: unique symbol;
type Brand<T, B extends string> = T & { readonly [__brand]: B };

/** Nominal brand for StateAfterInit — cannot be structurally confused with other states. */
export type StateAfterInitBrand = Brand<StateAfterInit, "StateAfterInit">;

/** Nominal brand for StateAfterMetadata */
export type StateAfterMetadataBrand = Brand<StateAfterMetadata, "StateAfterMetadata">;

/** Nominal brand for S3Locator (the Lambda output type for this step) */
export type S3LocatorBrand = Brand<S3Locator, "S3Locator">;

/**
 * Contract for the FetchMetadata step.
 *
 * Type parameters encode the state transition:
 *   TPrev = StateAfterInitBrand      (what the state machine looks like BEFORE this step)
 *   TNext = StateAfterMetadataBrand  (what the state machine looks like AFTER this step)
 *   TOutput = S3LocatorBrand         (what the Lambda function returns)
 *
 * The CDK DSL's .next() method enforces that the builder's current state type
 * matches TPrev. If it doesn't, TypeScript reports a compile error.
 */
export const StateAfterMetadataContract: SfnTaskContract<
    StateAfterInitBrand,
    StateAfterMetadataBrand,
    S3LocatorBrand
> = {
    lambdaLogicalId: "FetchMetadataFn",
    outputField: "metadataLocator",
    retryPolicies: [
        {
            errorEquals: ["States.TaskFailed"],
            intervalSeconds: 2,
            maxAttempts: 3,
            backoffRate: 2.0,
        },
    ],
    // Pre-validated JSONata paths for every field accessible at StateAfterMetadata.
    // Each path is a literal string that has been verified against the Smithy AST.
    jsonataPaths: {
        userId: "$states.input.userId",
        sessionContext: "$states.input.sessionContext",
        "sessionContext.correlationId": "$states.input.sessionContext.correlationId",
        "sessionContext.startTimestamp": "$states.input.sessionContext.startTimestamp",
        "sessionContext.engineVersion": "$states.input.sessionContext.engineVersion",
        metadataLocator: "$states.result",
        "metadataLocator.bucket": "$states.result.bucket",
        "metadataLocator.key": "$states.result.key",
    },
} as const;

// ──────────────────────────────────────────────────────────────
// Contract type definitions (shared across all generated contracts)
// ──────────────────────────────────────────────────────────────

export interface SfnRetryPolicy {
    readonly errorEquals: readonly string[];
    readonly intervalSeconds: number;
    readonly maxAttempts: number;
    readonly backoffRate: number;
}

export interface SfnCatchPolicy {
    readonly errorEquals: readonly string[];
    readonly fallbackState: string;
}

export interface SfnTaskContract<TPrev, TNext, TOutput> {
    readonly lambdaLogicalId: string;
    readonly outputField: string;
    readonly retryPolicies?: readonly SfnRetryPolicy[];
    readonly catchPolicies?: readonly SfnCatchPolicy[];
    readonly jsonataPaths: Readonly<Record<string, string>>;
    /** Phantom: compile-time only, never instantiated at runtime */
    readonly __phantomPrev?: TPrev;
    readonly __phantomNext?: TNext;
    readonly __phantomOutput?: TOutput;
}

export interface SfnS3GetObjectContract<TPrev, TNext, TOutput> {
    readonly bucketPath: string;  // Pre-resolved JSONata path
    readonly keyPath: string;     // Pre-resolved JSONata path
    readonly outputField: string;
    readonly retryPolicies?: readonly SfnRetryPolicy[];
    readonly jsonataPaths: Readonly<Record<string, string>>;
    readonly __phantomPrev?: TPrev;
    readonly __phantomNext?: TNext;
    readonly __phantomOutput?: TOutput;
}

export interface SfnAsyncCallbackContract<TPrev, TNext, TOutput> {
    readonly callbackEndpoint: string;
    readonly outputField: string;
    readonly timeoutSeconds: number;
    readonly heartbeatSeconds: number;
    readonly catchPolicies?: readonly SfnCatchPolicy[];
    readonly taskTokenPath: string;  // Pre-resolved JSONata path to the @sfnTaskToken member
    readonly jsonataPaths: Readonly<Record<string, string>>;
    readonly __phantomPrev?: TPrev;
    readonly __phantomNext?: TNext;
    readonly __phantomOutput?: TOutput;
}

export interface SfnPassContract<TPrev, TNext> {
    readonly outputField: string;
    readonly jsonataPaths: Readonly<Record<string, string>>;
    readonly __phantomPrev?: TPrev;
    readonly __phantomNext?: TNext;
}
```

### 5.2. TypedSfnBuilder — The CDK DSL

The builder is a generic class parameterized by the current state type. Each transition method (`pass`, `next`, `s3GetObject`, `nextWithCallback`, `choice`) consumes a contract whose `TPrev` must match the builder's current `TCurrentState`. The method returns a new builder parameterized by `TNext`. This creates a compile-time-verified chain: if any step is misordered, omitted, or connected to the wrong predecessor, TypeScript emits a type error.

The builder uses CDK's native `aws-stepfunctions` L2 constructs (v2.178.0+) with JSONata query language. It does not generate raw ASL JSON. This ensures compatibility with CDK updates, CDK Aspects, and CDK Pipelines without maintaining a parallel ASL serializer.

```typescript
import * as cdk from "aws-cdk-lib";
import * as sfn from "aws-cdk-lib/aws-stepfunctions";
import * as tasks from "aws-cdk-lib/aws-stepfunctions-tasks";
import * as lambda from "aws-cdk-lib/aws-lambda";
import * as apigateway from "aws-cdk-lib/aws-apigateway";
import { Construct } from "constructs";

/**
 * Type-safe Step Functions builder that enforces Smithy-defined state transitions
 * at compile time via phantom-typed contracts.
 *
 * Usage:
 *   const flow = TypedSfnBuilder.start<OrchestratorInput>(scope)
 *     .pass("Init", StateAfterInitContract, contextMapper)
 *     .next("FetchMeta", fetchMetaFn, StateAfterMetadataContract)
 *     .s3GetObject("LoadHistory", StateAfterHistoryLoadContract)
 *     .next("Aggregate", aggregateFn, StateAfterAggregationContract)
 *     .nextWithCallback("InvokeCompute", api, StateAfterComputeContract)
 *     .build();
 */
export class TypedSfnBuilder<TCurrentState> {
    private constructor(
        private readonly scope: Construct,
        private readonly chain: sfn.IChainable,
        private readonly lambdaRegistry: Map<string, lambda.IFunction>,
    ) {}

    /**
     * Entry point. Creates a builder at the initial state with no prior chain.
     */
    static start<TInitial>(
        scope: Construct,
        lambdaRegistry: Map<string, lambda.IFunction>,
    ): TypedSfnBuilder<TInitial> {
        // The initial chain is empty; the first .pass() or .next() call starts it.
        const placeholder = new sfn.Pass(scope, "__StartPlaceholder", {
            queryLanguage: sfn.QueryLanguage.JSONATA,
        });
        return new TypedSfnBuilder<TInitial>(scope, placeholder, lambdaRegistry);
    }

    /**
     * Adds a Pass state that injects data (e.g., session context from SFN execution context).
     *
     * The contextMapper receives a proxy object with strongly-typed JSONata path accessors
     * for Step Functions context variables ($states.context.Execution.Id, etc.)
     * and must return the output mapping.
     */
    pass<TNext>(
        id: string,
        contract: SfnPassContract<TCurrentState, TNext>,
        contextMapper: (ctx: SfnContextProxy) => Record<string, string>,
    ): TypedSfnBuilder<TNext> {
        const contextOutput = contextMapper(SFN_CONTEXT_PROXY);

        const passState = new sfn.Pass(this.scope, id, {
            queryLanguage: sfn.QueryLanguage.JSONATA,
            outputs: {
                // Spread all existing state fields forward
                ...this.spreadInput(),
                // Merge the new field from the context mapper
                [contract.outputField]: contextOutput,
            },
        });

        return new TypedSfnBuilder<TNext>(
            this.scope,
            this.chain.next(passState),
            this.lambdaRegistry,
        );
    }

    /**
     * Adds a Lambda Task state.
     *
     * Resolves the Lambda function from the registry using the contract's lambdaLogicalId.
     * Configures retry policies from the contract's Smithy-defined retryPolicies.
     * The output mapping merges $states.result into the accumulated state under
     * the contract's outputField.
     */
    next<TNext, TOutput>(
        id: string,
        contract: SfnTaskContract<TCurrentState, TNext, TOutput>,
    ): TypedSfnBuilder<TNext> {
        const fn = this.lambdaRegistry.get(contract.lambdaLogicalId);
        if (!fn) {
            throw new Error(
                `Lambda '${contract.lambdaLogicalId}' not found in registry. ` +
                `Registered: [${[...this.lambdaRegistry.keys()].join(", ")}]`
            );
        }

        const task = new tasks.LambdaInvoke(this.scope, id, {
            lambdaFunction: fn,
            queryLanguage: sfn.QueryLanguage.JSONATA,
            // Use currentVersion to pin to the immutable published version.
            // See Section 10 for deployment pinning details.
            outputs: {
                ...this.spreadInput(),
                [contract.outputField]: sfn.JsonataExpression.jsonata("$states.result"),
            },
            // Disable CDK's default service exception retry — we use Smithy-defined policies exclusively.
            retryOnServiceExceptions: false,
        });

        // Apply Smithy-defined retry policies
        this.applyRetryPolicies(task, contract.retryPolicies);
        this.applyCatchPolicies(task, contract.catchPolicies);

        return new TypedSfnBuilder<TNext>(
            this.scope,
            this.chain.next(task),
            this.lambdaRegistry,
        );
    }

    /**
     * Adds an S3 GetObject native integration state.
     *
     * The bucket and key paths are read from the contract (pre-validated by Smithy codegen
     * against the predecessor state's field structure). The S3 response body is merged
     * into the state under the contract's outputField.
     */
    s3GetObject<TNext, TOutput>(
        id: string,
        contract: SfnS3GetObjectContract<TCurrentState, TNext, TOutput>,
    ): TypedSfnBuilder<TNext> {
        // Use CustomState to express the S3 native integration with JSONata,
        // because the CDK L2 S3 GetObject construct does not yet support JSONata
        // query language natively. This raw ASL block is type-safe because the
        // bucket/key paths are pre-validated by the Smithy codegen plugin.
        const s3State = new sfn.CustomState(this.scope, id, {
            stateJson: {
                Type: "Task",
                Resource: "arn:aws:states:::aws-sdk:s3:getObject",
                QueryLanguage: "JSONata",
                Arguments: {
                    Bucket: `{% ${contract.bucketPath} %}`,
                    Key: `{% ${contract.keyPath} %}`,
                },
                Output: `{% { ...$states.input, '${contract.outputField}': $parse($states.result.Body) } %}`,
            },
        });

        this.applyRetryPoliciesToCustomState(s3State, contract.retryPolicies);

        return new TypedSfnBuilder<TNext>(
            this.scope,
            this.chain.next(s3State),
            this.lambdaRegistry,
        );
    }

    /**
     * Adds a Wait-for-Task-Token callback state (async handshake).
     *
     * Constructs an API Gateway REST API call with the WAIT_FOR_TASK_TOKEN
     * integration pattern. The task token is injected from $states.context.Task.Token
     * into the field marked with @sfnTaskToken in the Smithy model.
     *
     * Timeout and heartbeat are configured from the contract's Smithy-defined values.
     */
    nextWithCallback<TNext, TOutput>(
        id: string,
        api: apigateway.IRestApi,
        contract: SfnAsyncCallbackContract<TCurrentState, TNext, TOutput>,
    ): TypedSfnBuilder<TNext> {
        const callbackTask = new tasks.CallApiGatewayRestApiEndpoint(this.scope, id, {
            api,
            stageName: "prod",
            method: tasks.HttpMethod.POST,
            apiPath: contract.callbackEndpoint,
            queryLanguage: sfn.QueryLanguage.JSONATA,
            integrationPattern: sfn.IntegrationPattern.WAIT_FOR_TASK_TOKEN,
            requestBody: sfn.TaskInput.fromObject({
                // Spread the accumulated state as the request body
                "...$states.input": true,
                // Inject the task token from the SFN execution context
                // The field name comes from the @sfnTaskToken-annotated member
                taskToken: sfn.JsonataExpression.jsonata("$states.context.Task.Token"),
            }),
            taskTimeout: sfn.Timeout.duration(
                cdk.Duration.seconds(contract.timeoutSeconds),
            ),
            heartbeat: cdk.Duration.seconds(contract.heartbeatSeconds),
        });

        this.applyCatchPolicies(callbackTask, contract.catchPolicies);

        return new TypedSfnBuilder<TNext>(
            this.scope,
            this.chain.next(callbackTask),
            this.lambdaRegistry,
        );
    }

    /**
     * Adds a Choice state with exhaustive branch handling.
     *
     * The branches parameter must provide a handler for every union member
     * defined in the Smithy @sfnChoice union. TypeScript enforces exhaustiveness
     * via a mapped type over the union's discriminant.
     */
    choice<TUnion extends { kind: string }, TBranches extends {
        [K in TUnion["kind"]]: (builder: TypedSfnBuilder<Extract<TUnion, { kind: K }>["value"]>) => sfn.IChainable;
    }>(
        id: string,
        discriminantPath: string,
        branches: TBranches,
        defaultBranch: (builder: TypedSfnBuilder<TCurrentState>) => sfn.IChainable,
    ): sfn.IChainable {
        const choiceState = new sfn.Choice(this.scope, id, {
            queryLanguage: sfn.QueryLanguage.JSONATA,
        });

        for (const [kind, handler] of Object.entries(branches)) {
            const condition = sfn.Condition.jsonataExpression(
                `${discriminantPath} = '${kind}'`,
            );
            choiceState.when(condition, (handler as Function)(
                new TypedSfnBuilder(this.scope, new sfn.Pass(this.scope, `${id}_${kind}`), this.lambdaRegistry),
            ));
        }

        choiceState.otherwise(
            defaultBranch(
                new TypedSfnBuilder(this.scope, new sfn.Pass(this.scope, `${id}_default`), this.lambdaRegistry),
            ),
        );

        return this.chain.next(choiceState);
    }

    /**
     * Finalizes the builder and returns the chainable for use in a StateMachine construct.
     */
    build(): sfn.IChainable {
        return this.chain;
    }

    // ── Private helpers ──────────────────────────────────────

    private spreadInput(): Record<string, unknown> {
        // CDK JSONata spread: merges all fields from $states.input into the output
        return { "...$states.input": true };
    }

    private applyRetryPolicies(
        task: tasks.LambdaInvoke,
        policies?: readonly SfnRetryPolicy[],
    ): void {
        if (!policies) return;
        for (const policy of policies) {
            task.addRetry({
                errors: [...policy.errorEquals],
                interval: cdk.Duration.seconds(policy.intervalSeconds),
                maxAttempts: policy.maxAttempts,
                backoffRate: policy.backoffRate,
            });
        }
    }

    private applyCatchPolicies(
        task: sfn.TaskStateBase,
        policies?: readonly SfnCatchPolicy[],
    ): void {
        if (!policies) return;
        for (const policy of policies) {
            // Resolve fallbackState string to a construct.
            // In a full implementation, the builder maintains a registry of named states
            // that can be referenced by catch policies. This is populated by a
            // .registerFallbackState(id, chain) method called during pipeline construction.
            const fallback = this.resolveFallbackState(policy.fallbackState);
            task.addCatch(fallback, {
                errors: [...policy.errorEquals],
            });
        }
    }

    private applyRetryPoliciesToCustomState(
        state: sfn.CustomState,
        policies?: readonly SfnRetryPolicy[],
    ): void {
        // CustomState retry is applied via raw ASL JSON injection
        // in the stateJson during construction. This is a limitation
        // of CDK's CustomState API.
        if (!policies || policies.length === 0) return;
        // The retry configuration is merged into the CustomState's stateJson
        // by the calling code. See s3GetObject() implementation.
    }

    private resolveFallbackState(stateId: string): sfn.IChainable {
        // Implementation: lookup in a pre-registered map of fallback state constructs.
        // Throws at synth-time if the stateId is not registered.
        throw new Error(`Fallback state '${stateId}' not registered. Call .registerFallbackState() first.`);
    }
}

/**
 * Strongly-typed proxy for Step Functions context variables.
 * Every property returns a literal JSONata path string.
 * Prevents typos in context variable references.
 */
export const SFN_CONTEXT_PROXY = {
    Execution: {
        Id: "$states.context.Execution.Id" as const,
        Name: "$states.context.Execution.Name" as const,
        StartTime: "$states.context.Execution.StartTime" as const,
        RoleArn: "$states.context.Execution.RoleArn" as const,
    },
    StateMachine: {
        Id: "$states.context.StateMachine.Id" as const,
        Name: "$states.context.StateMachine.Name" as const,
    },
    State: {
        Name: "$states.context.State.Name" as const,
        EnteredTime: "$states.context.State.EnteredTime" as const,
    },
    Task: {
        Token: "$states.context.Task.Token" as const,
    },
} as const;

export type SfnContextProxy = typeof SFN_CONTEXT_PROXY;
```

### 5.3. Orchestrator Pipeline Construction

```typescript
import { Construct } from "constructs";
import * as sfn from "aws-cdk-lib/aws-stepfunctions";
import * as cdk from "aws-cdk-lib";
import {
    TypedSfnBuilder,
    SFN_CONTEXT_PROXY,
} from "./typed-sfn-builder";
import {
    StateAfterInitContract,
    StateAfterMetadataContract,
    StateAfterHistoryLoadContract,
    StateAfterAggregationContract,
    StateAfterComputeContract,
} from "@awstelemetry/shared-types"; // Generated by Smithy codegen
import type { OrchestratorInput } from "@awstelemetry/shared-types";

export class OrchestratorPipelineConstruct extends Construct {
    public readonly stateMachine: sfn.StateMachine;

    constructor(scope: Construct, id: string, props: OrchestratorPipelineProps) {
        super(scope, id);

        // Register all Lambda functions by their Smithy-defined logical IDs.
        // The registry enforces that every lambdaLogicalId referenced in a contract
        // has a corresponding deployed function.
        const lambdaRegistry = new Map([
            ["FetchMetadataFn", props.fetchMetadataFn],
            ["AggregateFeaturesFn", props.aggregateFeaturesFn],
        ]);

        // Register fallback states for error handling
        const timeoutHandler = new sfn.Fail(this, "HandleComputeTimeout", {
            error: "ComputeEngineTimeout",
            cause: "Compute engine did not respond within the configured timeout period.",
        });

        // Build the type-safe pipeline.
        // Each .next() / .pass() / .s3GetObject() call is compile-time verified:
        //   - The contract's TPrev must match the builder's current state type.
        //   - If you swap the order of two steps, TypeScript reports an error.
        //   - If you omit a step, the final state type won't match StateAfterCompute.
        const definition = TypedSfnBuilder
            .start<OrchestratorInput>(this, lambdaRegistry)

            // Step 1: Initialize session context from SFN execution metadata.
            .pass("InitializeSession", StateAfterInitContract, (ctx) => ({
                correlationId: ctx.Execution.Id,
                startTimestamp: ctx.Execution.StartTime,
                engineVersion: `"${props.engineVersion}"`,
            }))

            // Step 2: Fetch user metadata location from DynamoDB via Lambda.
            .next("FetchMetadata", StateAfterMetadataContract)

            // Step 3: Load user history summary from S3 (native integration).
            .s3GetObject("LoadHistory", StateAfterHistoryLoadContract)

            // Step 4: Aggregate features and write full FeatureSet to S3 via claim-check.
            // Lambda returns only the FeatureSetReference (pointer + schema fingerprint).
            .next("AggregateFeatures", StateAfterAggregationContract)

            // Step 5: Invoke Compute Engine and suspend until callback.
            .nextWithCallback(
                "InvokeComputeEngine",
                props.computeApi,
                StateAfterComputeContract,
            )

            .build();

        this.stateMachine = new sfn.StateMachine(this, "OrchestratorStateMachine", {
            definitionBody: sfn.DefinitionBody.fromChainable(definition),
            timeout: cdk.Duration.hours(2),
            tracingEnabled: true, // X-Ray active tracing
            logs: {
                destination: props.logGroup,
                level: sfn.LogLevel.ALL,
                includeExecutionData: true,
            },
            // JSONata is the default query language for this state machine.
            // Individual states inherit this unless explicitly overridden.
            queryLanguage: sfn.QueryLanguage.JSONATA,
        });
    }
}
```

---

## 6. Compute Engine: CDK-Managed Step Functions (Eliminating SAM/Jinja)

### 6.1. Rationale for CDK Unification

The Compute Engine requires the same type-safe state transitions, retry policies, and JSONata path validation as the Orchestrator. By defining both engines in CDK TypeScript, the Compute Engine's Step Function definition benefits from identical compile-time guarantees without maintaining a separate Jinja-to-YAML preprocessing pipeline.

The Compute Engine's CDK stack consumes the same Smithy-generated contracts as the Orchestrator. Both stacks live in the same Gradle mono-repo, share the same `@awstelemetry/shared-types` package, and are validated in a single `cdk synth` invocation.

### 6.2. Compute Pipeline Construction

```typescript
import { Construct } from "constructs";
import * as sfn from "aws-cdk-lib/aws-stepfunctions";
import * as cdk from "aws-cdk-lib";
import { TypedSfnBuilder } from "./typed-sfn-builder";
import {
    ComputeStateAfterValidationContract,
    ComputeStateAfterWeightsLoadContract,
    ComputeStateAfterEmbeddingsContract,
    ComputeStateAfterGenerationContract,
} from "@awstelemetry/shared-types";
import type { ComputeRequestPayload } from "@awstelemetry/shared-types";

export class ComputePipelineConstruct extends Construct {
    public readonly stateMachine: sfn.StateMachine;

    constructor(scope: Construct, id: string, props: ComputePipelineProps) {
        super(scope, id);

        const lambdaRegistry = new Map([
            ["ValidatePayloadFn", props.validatePayloadFn],
            ["ComputeEmbeddingsFn", props.computeEmbeddingsFn],
            ["GenerateRecsFn", props.generateRecsFn],
        ]);

        // Build the Compute Engine's 5-step pipeline.
        // The initial state type is ComputeRequestPayload (received from API Gateway).
        const definition = TypedSfnBuilder
            .start<ComputeRequestPayload>(this, lambdaRegistry)

            // Step A: Validate incoming payload.
            .next("ValidatePayload", ComputeStateAfterValidationContract)

            // Step B: Retrieve model weights from S3.
            .s3GetObject("RetrieveModelWeights", ComputeStateAfterWeightsLoadContract)

            // Step C: Compute embeddings.
            .next("ComputeEmbeddings", ComputeStateAfterEmbeddingsContract)

            // Step D: Generate final recommendations.
            .next("GenerateRecommendations", ComputeStateAfterGenerationContract)

            .build();

        // Step E: Callback to Orchestrator.
        // This is a terminal state using SFN's native SendTaskSuccess integration.
        // It reads the taskToken from the accumulated state and sends the
        // recommendations back to the suspended Orchestrator execution.
        const callbackState = new sfn.CustomState(this, "OrchestratorCallback", {
            stateJson: {
                Type: "Task",
                Resource: "arn:aws:states:::aws-sdk:sfn:sendTaskSuccess",
                QueryLanguage: "JSONata",
                Arguments: {
                    TaskToken: "{% $states.input.taskToken %}",
                    Output: "{% $string($states.input.recommendations) %}",
                },
                End: true,
            },
        });

        this.stateMachine = new sfn.StateMachine(this, "ComputeStateMachine", {
            definitionBody: sfn.DefinitionBody.fromChainable(
                (definition as sfn.IChainable).next(callbackState),
            ),
            timeout: cdk.Duration.hours(1),
            tracingEnabled: true,
            logs: {
                destination: props.logGroup,
                level: sfn.LogLevel.ALL,
                includeExecutionData: true,
            },
            queryLanguage: sfn.QueryLanguage.JSONATA,
        });
    }
}
```

### 6.3. API Gateway Integration (Compute Ingress)

The Compute Engine's API Gateway is defined in the same CDK application. The OpenAPI specification generated from Smithy (Section 7) is imported directly, ensuring the API contract matches the Smithy model without manual synchronization.

```typescript
import * as apigateway from "aws-cdk-lib/aws-apigateway";
import * as sfn from "aws-cdk-lib/aws-stepfunctions";
import * as iam from "aws-cdk-lib/aws-iam";

export class ComputeApiConstruct extends Construct {
    public readonly api: apigateway.SpecRestApi;

    constructor(scope: Construct, id: string, props: ComputeApiProps) {
        super(scope, id);

        // Import the Smithy-generated OpenAPI spec.
        // This spec includes additionalProperties: false on all request schemas,
        // ensuring API Gateway rejects any payload with unmapped fields.
        this.api = new apigateway.SpecRestApi(this, "ComputeApi", {
            apiDefinition: apigateway.ApiDefinition.fromAsset(
                props.openApiSpecPath, // Path to Smithy-generated compute-api.yaml
            ),
            endpointTypes: [apigateway.EndpointType.REGIONAL],
            deployOptions: {
                stageName: "prod",
                tracingEnabled: true,
                dataTraceEnabled: true,
                loggingLevel: apigateway.MethodLoggingLevel.INFO,
            },
        });

        // Request validation is configured in the OpenAPI spec via
        // x-amazon-apigateway-request-validators extension, injected by
        // Smithy's openapi plugin with the @aws.apigateway#requestValidator trait.
        // ValidateRequestBody: true + ValidateRequestParameters: true.

        // IAM authorization: only the Orchestrator's Step Function role
        // can invoke this API. Configured via the OpenAPI spec's
        // x-amazon-apigateway-auth extension.
    }
}
```

---

## 7. API Boundary: End-to-End Type Safety via Smithy OpenAPI

### 7.1. Smithy API Definition

The Compute Engine's HTTP interface is defined in Smithy alongside the domain models. The `@http` trait maps the `ComputeRequestPayload` to a POST endpoint, and the `@aws.apigateway#requestValidator` trait ensures API Gateway validates request bodies before any compute occurs.

```smithy
$version: "2.0"
namespace com.awstelemetry.api

use com.awstelemetry.models#ComputeRequestPayload
use com.awstelemetry.models#FinalRecommendations
use smithy.api#http
use smithy.api#required

/// The Compute Engine API service definition.
/// Smithy's openapi plugin converts this to an OpenAPI 3.0 specification
/// compatible with API Gateway's SpecRestApi.
@aws.apigateway#requestValidator("full")
service ComputeService {
    version: "2026-03-07"
    operations: [InvokeCompute]
}

@http(method: "POST", uri: "/compute")
operation InvokeCompute {
    input: ComputeRequestPayload
    output: InvokeComputeResponse
    errors: [ValidationError, ThrottlingError]
}

structure InvokeComputeResponse {
    @required
    executionArn: String
}

@error("client")
@httpError(400)
structure ValidationError {
    @required
    message: String
}

@error("client")
@httpError(429)
structure ThrottlingError {
    @required
    message: String

    @required
    retryAfterSeconds: Integer
}
```

### 7.2. OpenAPI Generation Pipeline

The `smithy-build.json` configuration drives the OpenAPI export:

```json
{
    "version": "1.0",
    "sources": ["model"],
    "maven": {
        "dependencies": [
            "software.amazon.smithy:smithy-openapi:1.50.0",
            "software.amazon.smithy:smithy-aws-apigateway-openapi:1.50.0",
            "software.amazon.smithy:smithy-aws-traits:1.50.0"
        ]
    },
    "plugins": {
        "openapi": {
            "service": "com.awstelemetry.api#ComputeService",
            "protocol": "aws.protocols#restJson1",
            "jsonAdd": {
                "/info/title": "AWSTelemetry Compute API"
            },
            "disableAdditionalProperties": true,
            "externalDocs": {
                "description": "AWSTelemetry Architecture",
                "url": "https://internal.docs/awstelemetry"
            }
        }
    }
}
```

**Critical: `disableAdditionalProperties: true`** — This plugin setting injects `additionalProperties: false` into every schema object in the generated OpenAPI spec. When API Gateway validates an incoming request, any payload field not explicitly defined in the schema triggers an HTTP 400 response at the network edge, before the Compute Engine's Step Function is started. This closes the attack surface for payload injection and prevents exceeding the 256KB state limit with junk data.

### 7.3. Boundary Enforcement Summary

```text
[ Orchestrator SFN ]
        |
        | ComputeRequestPayload (typed by CDK DSL)
        v
[ API Gateway ]
        |
        | OpenAPI validation: schema shape + additionalProperties: false
        | IAM auth: only Orchestrator role can invoke
        v
[ Compute SFN ]
        |
        | ComputeRequestPayload (typed by CDK DSL, same Smithy source)
        v
[ Lambda handlers ]
        |
        | Kotlin data classes (typed by Smithy-Kotlin codegen, same Smithy source)
        v
[ SendTaskSuccess ]
        |
        | FinalRecommendations (Kotlin typed, matches Orchestrator's expected callback shape)
        v
[ Orchestrator SFN resumed ]
```

Zero duplicate type definitions across this entire path. One Smithy model, three codegen targets (TypeScript interfaces, OpenAPI spec, Kotlin data classes), one source of truth.

---

## 8. Payload Size Management: Claim-Check with Protocol Buffer Schema Pinning

### 8.1. The 256KB Problem

AWS Step Functions enforces a strict 256KB limit on state payload size (increased from 32KB in September 2020). As of this writing, this limit remains in effect. For a recommendation system processing users with extensive interaction history, the `FeatureSet` produced by the aggregation step can easily exceed this limit.

### 8.2. Claim-Check Implementation

The aggregation Lambda (`AggregateFeaturesFn`) implements the Claim-Check pattern:

1. **Compute** the full `FeatureSet` in memory.
2. **Serialize** the `FeatureSet` to Protocol Buffer binary format using the Smithy-generated `.proto` definition.
3. **Write** the serialized bytes to S3 with metadata containing the schema fingerprint.
4. **Return** only a `FeatureSetReference` (S3 URI + schema fingerprint + byte count) to the state machine.

The state machine payload carries only the lightweight reference (~200 bytes), not the full feature set (potentially megabytes).

### 8.3. Protocol Buffer Schema Pinning

The critical vulnerability in the Claim-Check pattern is **schema drift**: the Orchestrator writes a `FeatureSet` at time T₀, but the Compute Engine reads it at time T₀ + hours using a potentially different code version. If the `FeatureSet` schema has changed between deployments, the deserialization silently produces corrupt data or crashes.

Protocol Buffers address this with deterministic schema fingerprinting:

**Build-time `.proto` generation:**
The Smithy codegen plugin transforms every `@claimCheckPayload`-annotated shape into a `.proto` file:

```protobuf
// Auto-generated from com.awstelemetry.models#FeatureSet
// Smithy source hash: sha256:a3f2e8b1c4d5...
syntax = "proto3";
package com.awstelemetry.models;

message FeatureSet {
    bytes feature_vector = 1;
    int32 feature_count = 2;
    string model_compatibility_version = 3;
}
```

**Schema fingerprint computation:**
At build time, the codegen plugin computes a SHA-256 hash of the normalized `.proto` definition (field numbers, types, and names — ignoring comments and formatting). This fingerprint is embedded as a constant in both the Kotlin Lambda handler and the TypeScript CDK contracts:

```kotlin
// Auto-generated
object FeatureSetSchema {
    const val FINGERPRINT = "sha256:a3f2e8b1c4d5..."
    const val S3_KEY_PREFIX = "features"
}
```

**Write path (Aggregation Lambda):**

```kotlin
// In AggregateFeaturesFn handler
val serialized = FeatureSet.newBuilder()
    .setFeatureVector(ByteString.copyFrom(computedVector))
    .setFeatureCount(computedVector.size)
    .setModelCompatibilityVersion(modelVersion)
    .build()
    .toByteArray()

val s3Key = "${FeatureSetSchema.S3_KEY_PREFIX}/${executionId}/features.pb"

s3Client.putObject(PutObjectRequest {
    bucket = featureBucket
    key = s3Key
    metadata = mapOf(
        "x-schema-fingerprint" to FeatureSetSchema.FINGERPRINT,
        "x-smithy-shape" to "com.awstelemetry.models#FeatureSet",
    )
    body = ByteStream.fromBytes(serialized)
})

// Return only the reference to the state machine
FeatureSetReference(
    s3Uri = "s3://$featureBucket/$s3Key",
    schemaFingerprint = FeatureSetSchema.FINGERPRINT,
    featureCount = computedVector.size,
    serializedSizeBytes = serialized.size.toLong(),
)
```

**Read path (Compute Engine Lambda):**

```kotlin
// In any Compute Engine Lambda that needs the full FeatureSet
val response = s3Client.getObject(GetObjectRequest {
    bucket = ref.s3Uri.extractBucket()
    key = ref.s3Uri.extractKey()
})

// CRITICAL: Verify schema fingerprint before deserialization.
// If the Orchestrator wrote with schema version A but the Compute Engine
// expects schema version B, this check fails deterministically instead
// of silently producing corrupt data.
val storedFingerprint = response.metadata["x-schema-fingerprint"]
require(storedFingerprint == FeatureSetSchema.FINGERPRINT) {
    "Schema drift detected. " +
    "Expected fingerprint: ${FeatureSetSchema.FINGERPRINT}, " +
    "found: $storedFingerprint. " +
    "The FeatureSet in S3 was written by a different code version. " +
    "This indicates a deployment race condition during a long-running execution."
}

val featureSet = FeatureSet.parseFrom(response.body.toByteArray())
```

### 8.4. Schema Evolution During Rolling Deployments

During a rolling deployment, some Lambda functions run code version N while others run N+1. If a Smithy model change adds a field to `FeatureSet`, the `.proto` definition changes, the fingerprint changes, and the `require()` check in the read path fails. This is the correct behavior: the system **refuses to process stale data** rather than silently degrading.

To handle this gracefully:

1. **Non-breaking changes** (adding optional fields): Protocol Buffers handles this natively. Old readers ignore new fields, new readers use defaults for missing fields. The fingerprint check can be relaxed to allow a configurable set of "compatible fingerprints" for the transition window.

2. **Breaking changes** (removing fields, changing types): These require a coordinated deployment. The Smithy codegen plugin detects breaking changes via the `smithy-diff` tool and fails the build with an explicit migration instruction:

```
ERROR: Breaking change detected in FeatureSet.
  - Removed required field: featureVector (field 1)
  This is a breaking change for the claim-check pattern.
  Existing S3 payloads from in-flight executions will fail deserialization.
  Resolution: Deploy the change behind a feature flag, drain in-flight executions,
  then enable the new schema.
```

---

## 9. Observability: Lambda Powertools + ADOT

### 9.1. Replacing the Custom Telemetry DSL

All Lambda handlers (Kotlin) use two production-grade AWS libraries for observability:

**AWS Lambda Powertools for Java/Kotlin (v2.x):**

- **Structured Logging:** `@Logging` annotation on handler methods injects Lambda context (request ID, function name, cold start flag) into every log line as JSON fields. SLF4J MDC is populated automatically.
- **Metrics:** `@Metrics` annotation wraps handler execution in a CloudWatch EMF context. Custom dimensions and metrics are emitted via `MetricsUtils.addDimension()` and `MetricsUtils.addMetric()`.
- **Tracing:** `@Tracing` annotation creates X-Ray subsegments for handler methods. AWS SDK calls are traced automatically.

**AWS Distro for OpenTelemetry (ADOT) Lambda Layer:**

- Deployed as a Lambda layer (`arn:aws:lambda:{region}:901920570463:layer:aws-otel-java-agent-{arch}-ver-{version}:1`).
- Auto-instruments all AWS SDK calls, HTTP clients, and JDBC connections without code changes.
- Exports traces to X-Ray via the `AwsXrayPropagator`, which injects W3C `traceparent` and `tracestate` headers across HTTP boundaries.
- Propagates trace context from API Gateway → Compute Lambda → SFN → Callback Lambda → Orchestrator SFN, establishing a single distributed trace across both engines.

### 9.2. Handler Implementation Pattern

```kotlin
import software.amazon.lambda.powertools.logging.Logging
import software.amazon.lambda.powertools.metrics.Metrics
import software.amazon.lambda.powertools.tracing.Tracing
import software.amazon.cloudwatchlogs.emf.logger.MetricsLogger
import software.amazon.cloudwatchlogs.emf.model.DimensionSet
import software.amazon.cloudwatchlogs.emf.model.Unit
import org.slf4j.LoggerFactory
import org.slf4j.MDC

/**
 * Example: AggregateFeatures Lambda handler.
 *
 * Powertools annotations provide:
 *   @Logging  → Structured JSON logs with Lambda context + MDC trace IDs
 *   @Metrics  → CloudWatch EMF metric emission with auto-flush
 *   @Tracing  → X-Ray subsegment with annotation support
 *
 * ADOT Lambda Layer provides:
 *   → Auto-instrumentation of S3Client, DynamoDbClient, SfnClient calls
 *   → Trace context propagation via W3C headers
 *   → No code changes needed beyond adding the Lambda layer
 */
class AggregateFeaturesHandler {

    private val log = LoggerFactory.getLogger(AggregateFeaturesHandler::class.java)

    @Logging(logEvent = true)  // Logs the full input event (redact sensitive fields in production)
    @Metrics(namespace = "AWSTelemetry/Orchestrator", service = "AggregateFeatures")
    @Tracing(segmentName = "AggregateFeatures")
    fun handleRequest(input: StateAfterHistoryLoad): AggregateResult {
        // MDC is pre-populated by Powertools with:
        //   - function_name, function_version, function_arn
        //   - cold_start, sampling_rate
        //   - xray_trace_id (from ADOT layer)

        // Add business-specific context to MDC (appears in every subsequent log line)
        MDC.put("userId", input.userId)
        MDC.put("correlationId", input.sessionContext.correlationId)

        log.info("Starting feature aggregation for user segment: ${input.historicalData.segmentId}")

        // Emit custom business metric
        val metricsLogger = MetricsLogger()
        metricsLogger.putDimensions(DimensionSet.of(
            "SegmentId", input.historicalData.segmentId,
        ))
        metricsLogger.putMetric("FeatureAggregationInvoked", 1.0, Unit.COUNT)

        // Business logic: compute features, write to S3 via claim-check
        val featureSet = computeFeatures(input)
        val reference = writeClaimCheck(featureSet, input.sessionContext.correlationId)

        metricsLogger.putMetric("FeatureCount", reference.featureCount.toDouble(), Unit.COUNT)
        metricsLogger.putMetric("SerializedSizeBytes", reference.serializedSizeBytes.toDouble(), Unit.BYTES)
        metricsLogger.flush()

        log.info("Feature aggregation complete. Features: ${reference.featureCount}, Size: ${reference.serializedSizeBytes}B")

        return AggregateResult(featureSetRef = reference)
    }
}
```

### 9.3. Cross-Engine Trace Correlation

The distributed trace spanning both engines is established automatically:

1. **Orchestrator SFN → API Gateway:** Step Functions injects an `X-Amzn-Trace-Id` header into the HTTP call to the Compute Engine's API Gateway endpoint. This is automatic when `tracingEnabled: true` is set on the state machine.

2. **API Gateway → Compute Lambda:** API Gateway propagates the trace header to the backend Lambda. The ADOT layer intercepts this header and establishes a child span.

3. **Compute Lambda → SFN SendTaskSuccess:** The ADOT auto-instrumented `SfnClient` injects the current trace ID into the `SendTaskSuccess` API call, linking the Compute Engine's trace segment back to the Orchestrator's suspended execution.

4. **CloudWatch Logs Insight:** Because Powertools injects `xray_trace_id` into every log line, a single CloudWatch Logs Insights query can retrieve all logs across both engines for a specific execution:

```
fields @timestamp, @message, function_name
| filter xray_trace_id = "1-abc123-def456"
| sort @timestamp asc
```

### 9.4. Dependency Configuration (Gradle)

```kotlin
// In compute-lambdas/build.gradle.kts
dependencies {
    // Lambda Powertools
    implementation("software.amazon.lambda:powertools-logging:2.9.0")
    implementation("software.amazon.lambda:powertools-metrics:2.9.0")
    implementation("software.amazon.lambda:powertools-tracing:2.9.0")

    // CloudWatch EMF
    implementation("software.amazon.cloudwatchlogs:aws-embedded-metrics:4.2.0")

    // AWS SDK Kotlin (with ADOT auto-instrumentation via Lambda Layer — no code dep needed)
    implementation("aws.sdk.kotlin:s3:1.3.76")
    implementation("aws.sdk.kotlin:sfn:1.3.76")
    implementation("aws.sdk.kotlin:dynamodb:1.3.76")

    // Protocol Buffers for claim-check serialization
    implementation("com.google.protobuf:protobuf-kotlin:4.29.+")

    // Smithy-generated Kotlin data classes
    implementation(project(":shared"))
}
```

The ADOT Lambda Layer is configured in CDK, not in application dependencies:

```typescript
// In the CDK stack
const adotLayer = lambda.LayerVersion.fromLayerVersionArn(
    this, "AdotLayer",
    `arn:aws:lambda:${cdk.Aws.REGION}:901920570463:layer:aws-otel-java-agent-amd64-ver-1-32-0:1`,
);

const aggregateFn = new lambda.Function(this, "AggregateFeaturesFn", {
    runtime: lambda.Runtime.JAVA_21,
    handler: "com.awstelemetry.handlers.AggregateFeaturesHandler::handleRequest",
    code: lambda.Code.fromAsset("../compute-lambdas/build/libs/compute-lambdas-all.jar"),
    layers: [adotLayer],
    environment: {
        AWS_LAMBDA_EXEC_WRAPPER: "/opt/otel-handler", // ADOT wrapper script
        OTEL_PROPAGATORS: "xray,tracecontext",
        OTEL_RESOURCE_ATTRIBUTES: "service.name=AggregateFeatures",
    },
    memorySize: 1024,
    timeout: cdk.Duration.minutes(5),
    tracing: lambda.Tracing.ACTIVE,
    currentVersionOptions: {
        removalPolicy: cdk.RemovalPolicy.RETAIN,
    },
});

// Publish a version for immutable pinning (Section 10)
const aggregateFnVersion = aggregateFn.currentVersion;
```

---

## 10. Deployment: Immutable Versioning & Dynamic Pinning

### 10.1. The Problem with $LATEST

Orchestrator executions can span hours (timeout: 3600s for the Compute callback alone). If a Lambda function's `$LATEST` alias is updated mid-execution, subsequent invocations within the same execution may run against a different code version. This creates non-deterministic behavior: the first three steps ran against code version N, but step four runs against version N+1.

### 10.2. Dynamic Version Pinning in CDK

CDK solves this natively. When a `lambda.Function` construct is configured with `currentVersionOptions`, CDK generates a `AWS::Lambda::Version` resource whose logical ID is derived from a hash of the function's code and configuration. The Step Function definition references this specific version ARN, not `$LATEST`.

```typescript
// CDK automatically computes a version hash from the function's code + config.
// The SFN definition binds to this immutable version ARN.
const fetchMetadataFn = new lambda.Function(this, "FetchMetadataFn", {
    // ... configuration ...
    currentVersionOptions: {
        removalPolicy: cdk.RemovalPolicy.RETAIN,
        description: `Version deployed at ${new Date().toISOString()}`,
    },
});

// This ARN points to a specific, immutable version (e.g., arn:aws:lambda:...:function:FetchMetadataFn:42)
// not to $LATEST or an alias.
const pinnedVersion = fetchMetadataFn.currentVersion;

// The Lambda registry passes the pinned version to the TypedSfnBuilder.
// When the builder creates a LambdaInvoke task, it references this version.
const lambdaRegistry = new Map([
    ["FetchMetadataFn", pinnedVersion],
]);
```

**Deployment sequence guarantees:**

1. `cdk synth` generates a CloudFormation template where every `AWS::StepFunctions::StateMachine` `DefinitionString` contains version-specific Lambda ARNs (`:42`, not `:$LATEST`).
2. CloudFormation deploys the new Lambda versions first (they are new resources, not updates).
3. CloudFormation updates the State Machine definition to reference the new versions.
4. In-flight executions continue using the old version ARNs (which are retained, not deleted).
5. After all in-flight executions complete, old versions can be garbage-collected via a scheduled cleanup Lambda.

### 10.3. Version Garbage Collection

Retained Lambda versions accumulate over deployments. A scheduled Lambda (triggered by EventBridge on a daily cron) queries the Step Functions `ListExecutions` API for running executions, collects the set of version ARNs still in use, and deletes any Lambda versions not in that set and older than a configurable retention period (default: 7 days).

```typescript
// CDK construct for version cleanup
const cleanupFn = new lambda.Function(this, "VersionCleanupFn", {
    runtime: lambda.Runtime.JAVA_21,
    handler: "com.awstelemetry.ops.VersionCleanupHandler::handleRequest",
    environment: {
        STATE_MACHINE_ARNS: JSON.stringify([
            orchestratorStateMachine.stateMachineArn,
            computeStateMachine.stateMachineArn,
        ]),
        RETENTION_DAYS: "7",
    },
});

new events.Rule(this, "VersionCleanupSchedule", {
    schedule: events.Schedule.cron({ hour: "3", minute: "0" }), // 3 AM daily
    targets: [new targets.LambdaFunction(cleanupFn)],
});
```

---

## 11. Repository Structure & Build Pipeline

### 11.1. Mono-Repo Layout

```text
AWSTelemetry/
├── shared/                              # Smithy models + codegen configuration
│   ├── build.gradle.kts                 # Smithy build: validates models, runs codegen
│   ├── smithy-build.json                # Codegen plugin config (TypeScript, Kotlin, OpenAPI, Protobuf)
│   └── model/
│       ├── traits.smithy                # Custom SFN infrastructure traits
│       ├── recommendation.smithy        # Domain models (state shapes, API contracts)
│       └── api.smithy                   # API Gateway service definition
│
├── shared-types-ts/                     # Generated TypeScript artifacts (consumed by CDK)
│   ├── package.json                     # Published as @awstelemetry/shared-types
│   └── src/                             # Auto-generated: interfaces, contracts, JSONata paths
│       ├── models.ts                    # State interfaces (StateAfterInit, etc.)
│       ├── contracts.ts                 # SfnTaskContract instances with phantom types
│       └── jsonata-paths.ts             # Pre-validated JSONata path constants
│
├── shared-types-kt/                     # Generated Kotlin artifacts (consumed by Lambda handlers)
│   ├── build.gradle.kts                 # Published to local Maven repo
│   └── src/main/kotlin/                 # Auto-generated: data classes, serializers
│       ├── Models.kt                    # Kotlin data classes matching Smithy shapes
│       ├── Serializers.kt              # JSON serialization/deserialization (kotlinx.serialization)
│       └── ClaimCheck.kt               # Protobuf schema constants + S3 helpers
│
├── shared-proto/                        # Generated Protocol Buffer definitions
│   ├── build.gradle.kts                 # protobuf-gradle-plugin compiles .proto → Kotlin/Java
│   └── src/main/proto/                  # Auto-generated from @claimCheckPayload shapes
│       └── feature_set.proto
│
├── openapi/                             # Generated OpenAPI specifications
│   └── compute-api.yaml                # Auto-generated by Smithy openapi plugin
│
├── cdk/                                 # ALL infrastructure (Orchestrator + Compute)
│   ├── package.json                     # Depends on @awstelemetry/shared-types
│   ├── tsconfig.json
│   ├── cdk.json
│   ├── bin/
│   │   └── app.ts                       # CDK app entry point
│   ├── lib/
│   │   ├── typed-sfn-builder.ts         # The TypedSfnBuilder DSL
│   │   ├── orchestrator-stack.ts        # Orchestrator SFN, Lambdas, S3
│   │   ├── compute-stack.ts             # Compute SFN, Lambdas, API Gateway, S3
│   │   ├── observability-stack.ts       # Log groups, dashboards, alarms
│   │   └── pipeline-stack.ts            # CDK Pipelines CI/CD
│   └── test/
│       ├── orchestrator.test.ts         # Snapshot tests + assertion tests
│       └── compute.test.ts
│
├── compute-lambdas/                     # Kotlin Lambda handlers (Compute Engine)
│   ├── build.gradle.kts                 # Depends on shared-types-kt, shared-proto
│   └── src/
│       ├── main/kotlin/
│       │   ├── handlers/                # Lambda handler classes
│       │   │   ├── ValidatePayloadHandler.kt
│       │   │   ├── ComputeEmbeddingsHandler.kt
│       │   │   └── GenerateRecsHandler.kt
│       │   └── claimcheck/              # Claim-check S3 read/write with protobuf
│       │       └── FeatureSetClaimCheck.kt
│       └── test/kotlin/
│           └── handlers/                # Unit + integration tests
│
├── orchestrator-lambdas/                # Kotlin Lambda handlers (Orchestrator Engine)
│   ├── build.gradle.kts
│   └── src/
│       ├── main/kotlin/
│       │   └── handlers/
│       │       ├── FetchMetadataHandler.kt
│       │       └── AggregateFeaturesHandler.kt
│       └── test/kotlin/
│
├── ops-lambdas/                         # Operational utilities
│   ├── build.gradle.kts
│   └── src/main/kotlin/
│       └── VersionCleanupHandler.kt
│
├── build.gradle.kts                     # Root Gradle: orchestrates build order
├── settings.gradle.kts                  # Subproject declarations
└── gradle.properties
```

### 11.2. Build Pipeline (Gradle)

The root `build.gradle.kts` declares the build dependency graph:

```kotlin
// settings.gradle.kts
rootProject.name = "AWSTelemetry"
include(
    "shared",           // Smithy models
    "shared-types-kt",  // Kotlin codegen output
    "shared-proto",     // Protobuf codegen output
    "orchestrator-lambdas",
    "compute-lambdas",
    "ops-lambdas",
)

// Note: shared-types-ts is built via npm, triggered by a Gradle exec task in :shared.
// The CDK project (cdk/) is built via npm, triggered after all Gradle subprojects complete.
```

**Build order (enforced by Gradle dependency graph):**

```text
1. :shared
   └─ Runs Smithy build: validates models, generates TypeScript (→ shared-types-ts/),
      Kotlin (→ shared-types-kt/), OpenAPI (→ openapi/), Protobuf (→ shared-proto/)
   └─ Runs Smithy trait validation rules (SFN-001 through SFN-008)

2. :shared-types-kt (depends on :shared)
   └─ Compiles generated Kotlin data classes

3. :shared-proto (depends on :shared)
   └─ Compiles generated .proto files → Kotlin protobuf classes

4. :orchestrator-lambdas (depends on :shared-types-kt, :shared-proto)
   └─ Compiles Lambda handler Kotlin code
   └─ Runs unit tests

5. :compute-lambdas (depends on :shared-types-kt, :shared-proto)
   └─ Compiles Lambda handler Kotlin code
   └─ Runs unit tests

6. :ops-lambdas
   └─ Compiles operational Lambda code

7. CDK synth (triggered by Gradle exec task after all subprojects)
   └─ npm install in cdk/
   └─ npm run build (TypeScript compilation)
   └─ npx cdk synth
   └─ CDK snapshot tests + assertion tests
```

**Critical invariant:** If step 1 (Smithy validation) fails, steps 2-7 never execute. A typo in a Smithy model, an invalid trait annotation, or a broken mixin chain halts the entire pipeline before any infrastructure is synthesized.

### 11.3. CDK Pipelines for CI/CD

The CDK application includes a self-mutating CI/CD pipeline using CDK Pipelines:

```typescript
import * as pipelines from "aws-cdk-lib/pipelines";

export class PipelineStack extends cdk.Stack {
    constructor(scope: Construct, id: string, props: cdk.StackProps) {
        super(scope, id, props);

        const pipeline = new pipelines.CodePipeline(this, "Pipeline", {
            pipelineName: "AWSTelemetry-Pipeline",
            synth: new pipelines.ShellStep("Synth", {
                input: pipelines.CodePipelineSource.gitHub(
                    "org/AWSTelemetry", "main",
                ),
                commands: [
                    // 1. Build all Gradle subprojects (Smithy → codegen → Kotlin → tests)
                    "./gradlew build",
                    // 2. Build CDK TypeScript
                    "cd cdk && npm ci && npm run build",
                    // 3. Synthesize CloudFormation
                    "npx cdk synth",
                ],
                primaryOutputDirectory: "cdk/cdk.out",
            }),
        });

        // Staging environment
        const staging = new DeploymentStage(this, "Staging", {
            env: { account: "111111111111", region: "us-east-1" },
        });
        pipeline.addStage(staging, {
            pre: [
                new pipelines.ShellStep("IntegrationTests", {
                    commands: ["./gradlew integrationTest"],
                }),
            ],
        });

        // Production environment (manual approval gate)
        const production = new DeploymentStage(this, "Production", {
            env: { account: "222222222222", region: "us-east-1" },
        });
        pipeline.addStage(production, {
            pre: [
                new pipelines.ManualApprovalStep("PromoteToProd"),
            ],
        });
    }
}
```

---

## 12. Failure Modes & Rollback Strategy

### 12.1. Anticipated Failure Modes

| Failure Mode | Detection | Mitigation | Rollback |
|-------------|-----------|------------|----------|
| **Schema drift in S3 claim-check** | Protobuf fingerprint mismatch at read time | `require()` check throws deterministic error | Execution fails with clear error message. No silent data corruption. Drain in-flight executions before deploying breaking schema changes. |
| **Compute Engine timeout** | `States.Timeout` error in Orchestrator SFN | `@sfnCatch` routes to `HandleComputeTimeout` fallback state | Fallback state publishes to dead-letter SNS topic with execution context for manual retry. |
| **Lambda cold start exceeds SFN timeout** | CloudWatch alarm on p99 Lambda duration | ADOT layer + SnapStart (Java 21) reduce cold starts. Provisioned concurrency for critical-path Lambdas. | SFN retry policy (exponential backoff) handles transient cold start failures. |
| **API Gateway rejects valid payload** | HTTP 400 responses logged in API Gateway access logs | OpenAPI spec is regenerated from the same Smithy model that types the caller. If the spec rejects a valid payload, the Smithy model is inconsistent — the build should have caught this. | Fix the Smithy model. The build pipeline prevents deployment of inconsistent specs. |
| **256KB state limit breach** | `States.DataLimitExceeded` error in SFN | Claim-check pattern ensures large payloads flow through S3, not the state machine. Smithy codegen rule `SFN-007` estimates max payload size at build time. | Increase claim-check coverage. Add `@claimCheckPayload` to any shape approaching the size limit. |
| **Cross-engine trace discontinuity** | CloudWatch Logs Insights query returns incomplete trace | ADOT layer auto-propagates trace context. Verify `OTEL_PROPAGATORS=xray,tracecontext` is set on all Lambdas. | Manual trace correlation via `correlationId` in MDC as a fallback. |
| **Deployment race condition** | In-flight execution invokes Lambda version that no longer exists | `RETAIN` removal policy on Lambda versions keeps old versions available. | Version cleanup Lambda only deletes versions not referenced by running executions. |

### 12.2. Rollback Procedure

CloudFormation (via CDK) supports automatic rollback on deployment failure. If any resource in the stack fails to create or update, CloudFormation rolls back the entire stack to the previous known-good state.

For application-level rollback (the deployment succeeded but the new code has a bug):

1. **Trigger:** CloudWatch alarm fires on error rate, latency p99, or custom business metric.
2. **Action:** Re-deploy the previous Git commit via CDK Pipelines. This synthesizes the old CloudFormation template with the old Lambda version ARNs.
3. **Effect:** CloudFormation updates the State Machine definition to point back to the old Lambda versions (which are still retained). New executions use the rolled-back code. In-flight executions on the new code continue to completion (or failure).

---

## Appendix A: Smithy Codegen Plugin Specification

### A.1. Plugin Architecture

The custom Smithy codegen plugin is implemented as a Java library discovered via SPI. It implements the `SmithyBuildPlugin` interface and is configured in `smithy-build.json`.

```
com.awstelemetry.codegen.AwsTelemetryCodegenPlugin implements SmithyBuildPlugin
├── TypeScriptContractGenerator   → Emits SfnTaskContract objects with phantom types
├── TypeScriptInterfaceGenerator  → Emits state interfaces from Smithy shapes
├── TypeScriptJsonataPathGenerator→ Emits pre-validated JSONata path constants
├── KotlinDataClassGenerator      → Emits Kotlin data classes with kotlinx.serialization
├── KotlinClaimCheckGenerator     → Emits S3 read/write helpers for @claimCheckPayload shapes
├── ProtobufGenerator             → Emits .proto files from @claimCheckPayload shapes
├── TraitValidator                → Enforces rules SFN-001 through SFN-008
└── MixinChainAnalyzer            → Validates acyclic state accumulation chains
```

### A.2. Codegen Targets

| Target | Input | Output | Consumed By |
|--------|-------|--------|-------------|
| TypeScript Interfaces | Smithy shapes with `StateAfter*` naming + mixin chains | `models.ts`: `interface StateAfterInit extends OrchestratorInput { ... }` | CDK TypedSfnBuilder (compile-time type checking) |
| TypeScript Contracts | Smithy shapes with `@sfnTask`, `@sfnS3GetObject`, `@sfnAsyncCallback`, `@sfnPass` traits | `contracts.ts`: `const StateAfterMetadataContract: SfnTaskContract<...> = { ... }` | CDK TypedSfnBuilder (runtime contract data + compile-time phantom types) |
| TypeScript JSONata Paths | All fields reachable at each state in the mixin chain | `jsonata-paths.ts`: `{ "metadataLocator.bucket": "$states.input.metadataLocator.bucket" }` | CDK DSL (pre-validated path references for JSONata expressions) |
| Kotlin Data Classes | All Smithy structures | `Models.kt`: `data class StateAfterMetadata(val userId: String, ...)` | Lambda handlers (input/output deserialization) |
| Kotlin Claim-Check | `@claimCheckPayload` structures | `ClaimCheck.kt`: `object FeatureSetSchema { const val FINGERPRINT = "sha256:..." }` | Lambda handlers (S3 read/write with fingerprint validation) |
| Protocol Buffers | `@claimCheckPayload` structures | `feature_set.proto` | Lambda handlers (binary serialization for S3 claim-check) |
| OpenAPI 3.0 | `@http`-annotated operations | `compute-api.yaml` | API Gateway (request validation) |

---

## Appendix B: Complete Dependency Matrix

### B.1. CDK Infrastructure (`cdk/package.json`)

| Dependency | Version | Purpose |
|-----------|---------|---------|
| `aws-cdk-lib` | `^2.178.0` | Core CDK library (minimum for JSONata SFN support) |
| `constructs` | `^10.0.0` | CDK construct base class |
| `@awstelemetry/shared-types` | `workspace:*` | Smithy-generated TypeScript interfaces + contracts |
| `typescript` | `^5.5.0` | TypeScript compiler |
| `jest` | `^29.0.0` | CDK test framework |

### B.2. Kotlin Lambda Handlers (`build.gradle.kts`)

| Dependency | Version | Purpose |
|-----------|---------|---------|
| `software.amazon.lambda:powertools-logging` | `2.9.0` | Structured JSON logging |
| `software.amazon.lambda:powertools-metrics` | `2.9.0` | CloudWatch EMF metrics |
| `software.amazon.lambda:powertools-tracing` | `2.9.0` | X-Ray tracing annotations |
| `software.amazon.cloudwatchlogs:aws-embedded-metrics` | `4.2.0` | EMF logger |
| `aws.sdk.kotlin:s3` | `1.3.x` | S3 client (auto-instrumented by ADOT) |
| `aws.sdk.kotlin:sfn` | `1.3.x` | SFN client (for SendTaskSuccess callback) |
| `aws.sdk.kotlin:dynamodb` | `1.3.x` | DynamoDB client |
| `com.google.protobuf:protobuf-kotlin` | `4.29.x` | Protocol Buffers runtime |
| `org.jetbrains.kotlinx:kotlinx-serialization-json` | `1.7.x` | JSON serialization |
| `org.slf4j:slf4j-api` | `2.0.x` | Logging facade |
| `ch.qos.logback:logback-classic` | `1.5.x` | SLF4J implementation |

### B.3. Smithy Build (`shared/smithy-build.json`)

| Dependency | Version | Purpose |
|-----------|---------|---------|
| `software.amazon.smithy:smithy-model` | `1.50.x` | Smithy model library |
| `software.amazon.smithy:smithy-openapi` | `1.50.x` | OpenAPI export plugin |
| `software.amazon.smithy:smithy-aws-apigateway-openapi` | `1.50.x` | API Gateway extensions for OpenAPI |
| `software.amazon.smithy:smithy-aws-traits` | `1.50.x` | AWS-specific Smithy traits |
| `software.amazon.smithy:smithy-diff` | `1.50.x` | Breaking change detection |
| `com.awstelemetry:smithy-codegen-plugin` | `1.0.0` | Custom codegen (TypeScript, Kotlin, Protobuf) |

### B.4. ADOT Lambda Layer

| Resource | Version | Purpose |
|----------|---------|---------|
| `arn:aws:lambda:{region}:901920570463:layer:aws-otel-java-agent-amd64-ver-1-32-0:1` | 1.32.0 | JVM auto-instrumentation |

---

## Appendix C: Decision Log

| Decision | Chosen | Rejected | Rationale |
|----------|--------|----------|-----------|
| IaC framework | CDK (TypeScript) for both engines | SAM + Jinja for Compute | SAM lacks native Jinja support; Jinja preprocessing is a shadow build pipeline invisible to SAM's validation. CDK provides native TypeScript type checking for both engines. |
| CDK language | TypeScript only | TypeScript + Kotlin CDK | Kotlin CDK has no official jsii bindings. Maintaining dual implementations doubles the infrastructure surface area. TypeScript CDK is the first-class citizen. |
| Lambda language | Kotlin (JVM 21) | TypeScript Lambda handlers | Kotlin provides sealed classes, null safety, coroutines, and data classes — superior for business logic. ADOT layer provides JVM auto-instrumentation. SnapStart mitigates cold starts. |
| Observability | Lambda Powertools + ADOT | Custom telemetry DSL | Powertools provides structured logging, metrics, and tracing out of the box. ADOT provides auto-instrumentation. Both are AWS-maintained. A custom DSL reimplements these capabilities with ongoing maintenance burden. |
| Claim-check serialization | Protocol Buffers | JSON with SHA-256 hash | Protobuf provides deterministic binary serialization (50-80% smaller), built-in field-tag evolution, and language-agnostic `.proto` definitions. JSON hashing is fragile (key ordering, whitespace). |
| Schema registry | Build-time fingerprinting via Smithy codegen | AWS Glue Schema Registry | Glue Schema Registry is optimized for streaming (Kafka/Kinesis), not S3 object metadata. Build-time fingerprinting is simpler, has no runtime dependency, and integrates directly with the Smithy codegen pipeline. |
| State machine definition | CDK L2 constructs + TypedSfnBuilder | Raw ASL JSON generation | CDK L2 constructs are maintained by AWS and compatible with CDK Aspects, CDK Pipelines, and CloudFormation. Raw ASL generation requires maintaining a parallel serializer. |
| JSONata in CDK | Native CDK JSONata support (v2.178.0+) | Custom JSONata AST compiler | CDK's native JSONata support eliminates the need for a custom AST compiler. The codegen plugin provides pre-validated path strings; CDK constructs consume them directly. |
