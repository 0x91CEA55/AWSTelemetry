# DESIGN-003: AWSTelemetry Core Architecture — Refined Proposal
**Status:** Proposed
**Date:** 2026-03-07
**Deciders:** Engineering Leadership, Platform Team

---

## Executive Summary

This document proposes a production-grade, exhaustive architecture for the AWSTelemetry distributed recommendation system. The system comprises a multi-engine pipeline: an Orchestrator Engine (data aggregation) and a Compute Engine (algorithmic generation), connected via an asynchronous Wait-for-Task-Token handshake over AWS Step Functions.
The governing principle is **absolute compile-time type safety** across all infrastructure and application boundaries. Every state transition, every Lambda payload, every JSONata expression, and every API contract must be statically proven before deployment. If the build succeeds, the distributed state machine is structurally correct.
Crucially, this architecture achieves this mandate while strictly adhering to organizational constraints. We must support a polyglot environment spanning AWS CDK for TypeScript, AWS CDK for Kotlin, and AWS SAM (YAML/Jinja). Rather than rewriting these frameworks or forcing a single uniform stack, we **enhance them**. We utilize **Smithy** as the singular source of truth, emitting targeted SDKs, Path Proxies, and Cryptographic Schema Hashes. We wrap native CDK constructs in extension functions and SAM templates in Pydantic-backed Jinja macros to seamlessly shift runtime integration bugs into the compile phase.

---

## Table of Contents
1. [Architectural Mandate & Governing Constraints](#1-architectural-mandate--governing-constraints)
2. [Technology Selection Rationale](#2-technology-selection-rationale)
3. [Schema Layer: Smithy as the Singular Source of Truth](#3-schema-layer-smithy-as-the-singular-source-of-truth)
4. [Distributed State Modeling](#4-distributed-state-modeling)
5. [Orchestrator Engine: State Machine DSL via Extension Functions](#5-orchestrator-engine-state-machine-dsl-via-extension-functions)
6. [Compute Engine: SAM + Jinja JSONata IR](#6-compute-engine-sam--jinja-jsonata-ir)
7. [API Boundary: End-to-End Type Safety via OpenAPI](#7-api-boundary-end-to-end-type-safety-via-openapi)
8. [Payload Management: Cryptographic Schema Pinning & Claim-Check](#8-payload-management-cryptographic-schema-pinning--claim-check)
9. [Observability: Coroutine-Safe Telemetry Engine](#9-observability-coroutine-safe-telemetry-engine)
10. [Deployment: Immutable Versioning & Dynamic Pinning](#10-deployment-immutable-versioning--dynamic-pinning)
11. [Repository Structure & Build Pipeline](#11-repository-structure--build-pipeline)
12. [Failure Modes & Rollback Strategy](#12-failure-modes--rollback-strategy)
13. [Appendix A: Smithy Codegen Plugin Specification](#appendix-a-smithy-codegen-plugin-specification)
14. [Appendix B: Complete Dependency Matrix](#appendix-b-complete-dependency-matrix)

---

## 1. Architectural Mandate & Governing Constraints
This document serves as the authoritative low-level blueprint for the AWSTelemetry system. The non-negotiable constraints are:
**P0 — Compile-Time Correctness:** Every state transition, Lambda input/output contract, JSONata path reference, and API boundary shape must be statically proven at build time. Zero runtime schema evaluation for infrastructure contracts.
**P1 — Embrace Polyglot Constraints:** The usage of SAM/Jinja for the Compute Engine and CDK (Kotlin and TypeScript variants) for the Orchestrator are fixed organizational realities. The architecture must provide turnkey safety solutions that plug directly into these existing stacks without demanding migrations.
**P2 — Single Schema Source of Truth:** One canonical schema definition (Smithy) drives all code generation. A schema change in one place propagates deterministically to Kotlin data classes, TypeScript interfaces, Python Pydantic models, and OpenAPI specs.
**P3 — Compute-Agnostic Observability:** Telemetry and structured logging must be thread-safe, coroutine-safe, and independent of specific runtimes (like Lambda). Aspect-Oriented Programming (AOP) annotations that fail during structured concurrency dispatcher switches are strictly prohibited.
**P4 — Deterministic State Size Management:** The 256KB Step Functions limit must be handled natively. Claim-check schema drift must result in deterministic build or hash-validation failures, never silent runtime deserialization exceptions.

---

## 2. Technology Selection Rationale
### 2.1. Why Smithy Remains the Schema Layer
Smithy is purpose-built for modeling service interfaces with traits, mixins, and code generation. It is the language behind the AWS SDKs. Its trait system is highly extensible, allowing us to seamlessly model the domain shapes (state payloads, API contracts, error types) and infrastructure metadata (task logical IDs, retry policies, and catch configurations).
### 2.2. Trimming the SFN DSL: Extension Functions over Custom Builders
Previous iterations (DESIGN-001 and 002) proposed a custom `TypedSfnBuilder` that completely wrapped and hid AWS CDK `L2` constructs. This creates a massive maintenance burden, effectively requiring an internal team to mirror AWS's release cycle.
**The Refinement:** We use Kotlin Extension Functions (e.g., `LambdaInvoke.Builder.io {}`) and TypeScript subclass wrappers (`TypedLambdaInvoke`). This achieves the exact same mathematical state-flow proof (`TPrev` -> `TNext`) but preserves full developer access to the underlying CDK construct and its native escape hatches (like `.retryOnServiceExceptions()`).
### 2.3. JSONata IR in SAM/Jinja
Attempting a full Directed Acyclic Graph (DAG) validation inside a Jinja YAML template is practically impossible without rewriting the CloudFormation parser.
**The Refinement:** We focus our Jinja compile-time checks on the two most critical pain points: **Path Typos** and **Unhandled Nulls**. We generate Python Pydantic Path Proxies from Smithy to validate variable paths during `sam build`. We then expose JSONata IR macros (`jsonata.getOrDefault`, `jsonata.hasValue`) to ensure safe JSONata string generation, completely eliminating raw, error-prone `{% raw %}` syntax.
### 2.4. Cryptographic Schema Pinning over Protocol Buffers
DESIGN-002 introduced Protocol Buffers for Claim-Check payloads. This violated P2 by layering a second schema language on top of Smithy, adding unnecessary serialization complexity.
**The Refinement:** We utilize Cryptographic Schema Pinning. The Smithy compiler generates a SHA-256 hash of the schema AST at build time. We continue using lightweight JSON serialization, but we inject this `schemaHash` into the S3 object metadata. The read-path explicitly asserts this hash, preventing schema drift deterministically.
### 2.5. Custom Telemetry Engine over Lambda Powertools Annotations
Relying on AWS Lambda Powertools annotations (`@Logging`, `@Metrics`) tightly couples business logic to the Lambda runtime and completely breaks MDC context when coroutines switch dispatchers (`withContext(Dispatchers.IO)`).
**The Refinement:** We implement a Dependency-Injected `TelemetryEngine` using `kotlinx.coroutines.slf4j.MDCContext()` and `aws.smithy.kotlin:telemetry-api`. This guarantees trace propagation across deep SDK calls and thread hops, rendering the logic completely compute-agnostic and ready for an ECS migration if ever required.

---

## 3. Schema Layer: Smithy as the Singular Source of Truth
### 3.1. Custom Smithy Traits for Infrastructure Metadata
Traits define the infrastructural metadata required to execute tasks. These are discovered via Java SPI during the Gradle build phase.
```smithy
$version: "2.0"
namespace com.awstelemetry.traits
/// Marks a structure as a Step Functions Task state backed by a Lambda function.
@trait(selector: "structure")
structure sfnTask {
    /// CloudFormation logical ID of the Lambda function construct.
    @required
    lambdaLogicalId: String
    /// The field name on the *next* state shape where the output is merged.
    @required
    outputField: String
}
/// Marks a structure as a Step Functions Pass state (data injection without compute).
@trait(selector: "structure")
structure sfnPass {
    @required
    outputField: String
}
/// Marks a structure as a Step Functions async callback (Wait-for-Task-Token).
@trait(selector: "structure")
structure sfnAsyncCallback {
    @required
    callbackEndpoint: String
    @required
    outputField: String
    @required
    timeoutSeconds: Integer
    @required
    heartbeatSeconds: Integer
}
/// Marks a union as a Step Functions Choice state with exhaustive branching.
@trait(selector: "union")
structure sfnChoice {
    @required
    defaultState: String
}
/// Injects Task Token via SFN context object.
@trait(selector: "member")
structure sfnTaskToken {}
/// Marks a structure as a Claim-Check payload. The codegen plugin generates
/// an AST SHA-256 hash for pinning in S3 metadata.
@trait(selector: "structure")
structure claimCheckPayload {
    @required
    s3KeyPrefix: String
}
/// Configures retry behavior for a Step Functions state.
@trait(selector: "structure")
structure sfnRetry {
    @required
    errorEquals: ErrorNameList,
    @required
    intervalSeconds: Integer,
    @required
    maxAttempts: Integer,
    @required
    backoffRate: Float
}
list ErrorNameList {
    member: String
}
```
### 3.2. Trait Validation Rules (Codegen Plugin)
The custom Smithy codegen plugin enforces structural invariants during the Gradle build. A violation fails the build instantly.
| Rule ID | Validation | Error if Violated |
|---------|-----------|-------------------|
| `SFN-001` | `@sfnTask.outputField` must reference a valid `@required` member on the target shape. | `"sfnTask on StateAfterMetadata: outputField 'metadataLocator' not found"` |
| `SFN-002` | Mixin chain must be acyclic. Each `StateAfter*` must mixin exactly one predecessor. | `"StateAfterAggregation: mixin chain contains cycle"` |
| `SFN-003` | `@sfnTaskToken` must be applied to exactly one `String` member for async callbacks. | `"sfnTaskToken missing on ComputeRequestPayload"` |
| `SFN-004` | `@sfnChoice` union must have at least two members. | `"sfnChoice on ResultClassification: union has only 1 member"` |
| `SFN-005` | `@sfnAsyncCallback.timeoutSeconds` must be > `heartbeatSeconds`. | `"sfnAsyncCallback on StateAfterCompute: timeout must be > heartbeat"` |
### 3.3. Domain Model (`recommendation.smithy`)
The domain model defines the state accumulation sequence for both engines. The `with` mixin syntax proves that state only accumulates.
```smithy
$version: "2.0"
namespace com.awstelemetry.models
use com.awstelemetry.traits#sfnTask
use com.awstelemetry.traits#sfnPass
use com.awstelemetry.traits#sfnAsyncCallback
use com.awstelemetry.traits#claimCheckPayload
use com.awstelemetry.traits#sfnTaskToken
use com.awstelemetry.traits#sfnRetry
// --- Shared Primitives ---
structure S3Ref {
    @required
    bucket: String,
    @required
    key: String
}
structure S3Ref {
    @required
    bucket: String,
    @required
    key: String
}
structure SessionContext {
    @required
    correlationId: String,
    @required
    startTimestamp: Timestamp
}
structure UserHistorySummary {
    @required
    totalListens: Integer,
    @required
    segmentId: String
}
@claimCheckPayload(s3KeyPrefix: "features")
structure FeatureSet {
    @required
    featureVector: Document,
    @required
    featureCount: Integer
}
structure FeatureSetReference {
    @required
    s3Ref: S3Ref,
    @required
    s3Uri: String,
    @required
    schemaHash: String
}
structure FinalRecommendations {
    @required
    recommendedItems: List<String>,
    @required
    modelVersion: String
}
// --- Orchestrator Flow (5 Steps) ---
structure OrchestratorInput {
    @required
    userId: String
}
@sfnPass(outputField: "sessionContext")
structure StateAfterInit with [OrchestratorInput] {
    @required
    sessionContext: SessionContext
}
@sfnTask(lambdaLogicalId: "FetchMetadataFn", outputField: "metadataLocator")
@sfnRetry(errorEquals: ["States.TaskFailed"], intervalSeconds: 2, maxAttempts: 3, backoffRate: 2.0)
structure StateAfterMetadata with [StateAfterInit] {
    @required
    metadataLocator: S3Ref
}
@sfnTask(lambdaLogicalId: "LoadHistoryFn", outputField: "historicalData")
structure StateAfterHistoryLoad with [StateAfterMetadata] {
    @required
    historicalData: UserHistorySummary
}
@sfnTask(lambdaLogicalId: "AggregateFeaturesFn", outputField: "featureSetRef")
structure StateAfterAggregation with [StateAfterHistoryLoad] {
    @required
    featureSetRef: FeatureSetReference
}
@sfnAsyncCallback(
    callbackEndpoint: "/compute",
    outputField: "recommendations",
    timeoutSeconds: 3600,
    heartbeatSeconds: 120
)
structure StateAfterCompute with [StateAfterAggregation] {
    @required
    recommendations: FinalRecommendations
}
// --- Compute Engine Flow ---
structure ComputeRequestPayload with [StateAfterAggregation] {
    @required
    @sfnTaskToken
    taskToken: String
}
@sfnTask(lambdaLogicalId: "ValidatePayloadFn", outputField: "isValid")
structure ComputeStateAfterValidation with [ComputeRequestPayload] {
    @required
    isValid: Boolean
}
// ... remaining Compute Engine steps ...
```

---

## 4. Distributed State Modeling
### 4.1. Execution Flow
The system operates as two distinct State Machines communicating asynchronously.
```text
[ ORCHESTRATOR ENGINE (CDK SFN) ]                      [ COMPUTE ENGINE (SAM SFN) ]
                |                                                     |
                v                                                     |
  ( Step 1: InitializeSession — Pass State )                          |
  { userId, sessionContext }                                          |
                |                                                     |
  ( Step 2: FetchMetadata — Lambda Task )                             |
  { ..., metadataLocator }                                            |
                |                                                     |
  ( Step 3: LoadHistory — Lambda Task )                               |
  { ..., historicalData }                                             |
                |                                                     |
  ( Step 4: AggregateFeatures — Lambda Task )                         |
  { ..., featureSetRef }  ← claim-check ref                           |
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
### 4.2. State Accumulation via Mixin Chains
Each `StateAfter*` shape uses Smithy's `with` (mixin) syntax to include all fields from the previous state plus the new fields produced by the current step. 
```
OrchestratorInput
    └─ StateAfterInit          = OrchestratorInput + { sessionContext }
        └─ StateAfterMetadata      = StateAfterInit + { metadataLocator }
            └─ StateAfterHistoryLoad   = StateAfterMetadata + { historicalData }
                └─ StateAfterAggregation   = StateAfterHistoryLoad + { featureSetRef }
                    └─ StateAfterCompute       = StateAfterAggregation + { recommendations }
```
In the emitted TypeScript/Kotlin codegen, this becomes a chain of interfaces/data classes where each extends its predecessor, mathematically proving state accumulation.

---

## 5. Orchestrator Engine: State Machine DSL via Extension Functions
To minimize abstraction overhead, we extend the native AWS CDK constructs. The Smithy code-generator emits phantom-typed Contracts defining the valid transitions.
### 5.1. Generated Contracts (TypeScript)
```typescript
declare const __brand: unique symbol;
type Brand<T, B extends string> = T & { readonly [__brand]: B };
export type StateAfterInitBrand = Brand<StateAfterInit, "StateAfterInit">;
export type StateAfterMetadataBrand = Brand<StateAfterMetadata, "StateAfterMetadata">;
export type S3RefBrand = Brand<S3Ref, "S3Ref">;
export interface SfnTaskContract<TPrev, TNext, TOutput> {
    readonly lambdaLogicalId: string;
    readonly outputField: string;
    readonly retryPolicies?: readonly any[];
    /** Phantom bounds */
    readonly __phantomPrev?: TPrev;
    readonly __phantomNext?: TNext;
    readonly __phantomOutput?: TOutput;
}
export const StateAfterMetadataContract: SfnTaskContract<
    StateAfterInitBrand,
    StateAfterMetadataBrand,
    S3RefBrand
> = {
    lambdaLogicalId: "FetchMetadataFn",
    outputField: "metadataLocator",
    retryPolicies: [{ errorEquals: ["States.TaskFailed"], intervalSeconds: 2, maxAttempts: 3, backoffRate: 2.0 }]
} as const;
```
### 5.2. Kotlin CDK: The `.io {}` Extension Function
We add an extension function `io` onto the native `LambdaInvoke.Builder` provided by AWS CDK for Kotlin.
```kotlin
// Context helper ensuring safe JSONata references
class SfnContextReceiver<TOutput> {
    // Exposes the typed Smithy output directly into the block's scope
    val result: GeneratedTaskResultProxy<TOutput> = getGeneratedProxy<TOutput>()
    // JSONata AST compilation helpers available exclusively inside the .io {} block
    fun getOrNull(path: String): String = "\$exists($path) ? $path : null"
    fun getOrDefault(path: String, default: String): String = "\$exists($path) and $path != null ? $path : $default"
    fun renderResultSelector(): Map<String, Any> { /* internal engine compilation */ return mapOf() }
}
// 1. The Extension Function Definition
fun <TPrev, TNext, TOutput> LambdaInvoke.Builder.io(
    contract: SfnTaskContract<TPrev, TNext, TOutput>,
    mapping: SfnContextReceiver<TOutput>.() -> Unit
): LambdaInvoke.Builder {
    val receiver = SfnContextReceiver<TOutput>()
    // Evaluate mapping block to validate paths and capture JSONata properties
    receiver.mapping()
    // Configure native CDK builder safely under the hood
    this.payloadResponseOnly(true)
        .outputPath(Jsonata.string("\$states.input"))
        .resultSelector(receiver.renderResultSelector()) 
        .resultPath("\$.${contract.outputField}")
    // Map Smithy-defined retries directly to native CDK
    contract.retryPolicies?.forEach { policy ->
        this.retryOnServiceExceptions(false)
        this.addRetry(RetryProps.builder()
            .errors(policy.errorEquals)
            .interval(Duration.seconds(policy.intervalSeconds))
            .maxAttempts(policy.maxAttempts)
            .backoffRate(policy.backoffRate)
            .build())
    }
    return this
}
```
**Execution Example (Kotlin CDK):**
```kotlin
val fetchMetadataTask = LambdaInvoke.Builder.create(this, "FetchMetadata")
    .lambdaFunction(lambdaRegistry[StateAfterMetadataContract.lambdaLogicalId]!!)
    .retryOnServiceExceptions(true) // We retain full access to CDK escape hatches!
    // The .io block restricts transition type to TPrev->TNext
    .io(StateAfterMetadataContract) {
        // 'this' is SfnContextReceiver. It exposes JSONata helpers and 'result' natively
        metadataLocator(getOrNull(result.s3Locator))
    }
    .build()
```
### 5.3. TypeScript CDK: The Typed Wrapper Approach
In TypeScript (where extension functions don't exist), we utilize a subclass `TypedLambdaInvoke`.
```typescript
import * as tasks from "aws-cdk-lib/aws-stepfunctions-tasks";
import * as sfn from "aws-cdk-lib/aws-stepfunctions";
import { Construct } from "constructs";
export interface TypedLambdaInvokeProps<TPrev, TNext, TOutput> extends Omit<tasks.LambdaInvokeProps, 'payload' | 'outputPath' | 'resultSelector' | 'resultPath'> {
    contract: SfnTaskContract<TPrev, TNext, TOutput>;
    io: (receiver: SfnContextReceiver<TOutput>) => Partial<TNext>;
}
export class TypedLambdaInvoke<TPrev, TNext, TOutput> extends tasks.LambdaInvoke {
    constructor(scope: Construct, id: string, props: TypedLambdaInvokeProps<TPrev, TNext, TOutput>) {
        const receiver = new SfnContextReceiver<TOutput>();
        const mappedProperties = props.io(receiver);
        super(scope, id, {
            ...props,
            payloadResponseOnly: true,
            outputPath: sfn.JsonataExpression.jsonata("$states.input"),
            resultSelector: mappedProperties,
            resultPath: `$.${props.contract.outputField}`,
            retryOnServiceExceptions: false
        });
        // Apply Smithy retries automatically
        if (props.contract.retryPolicies) {
            props.contract.retryPolicies.forEach(policy => {
                this.addRetry({
                    errors: policy.errorEquals,
                    interval: cdk.Duration.seconds(policy.intervalSeconds),
                    maxAttempts: policy.maxAttempts,
                    backoffRate: policy.backoffRate
                });
            });
        }
    }
}
// Usage Example
const fetchMetadataTask = new TypedLambdaInvoke(this, "FetchMetadata", {
    contract: StateAfterMetadataContract,
    lambdaFunction: lambdaRegistry.get(StateAfterMetadataContract.lambdaLogicalId)!,
    io: (receiver) => ({
        metadataLocator: receiver.getOrNull(receiver.result.s3Ref)
    })
});
```

---

## 6. Compute Engine: SAM + Jinja JSONata IR
The Compute Engine operates via AWS SAM (YAML). To enforce schema safety without parsing full DAGs in Jinja, we solve the two most critical runtime bugs: **Path Typos** and **Missing Null-Checks**.
### 6.1. Python Codegen: Pydantic Path Proxies
The Smithy-to-Python generator emits proxy classes loaded into the Jinja context during `sam build`.
```python
# Auto-generated by Smithy Python Codegen
class ComputeRequestPayloadProxy:
    def __init__(self, base_path="$states.input"):
        self._base_path = base_path
    @property
    def featureSetRef(self):
        return FeatureSetReferenceProxy(f"{self._base_path}.featureSetRef")
class FeatureSetReferenceProxy:
    def __init__(self, base_path):
        self._base_path = base_path
    @property
    def schemaHash(self):
        # Evaluates strictly to: "$states.input.featureSetRef.schemaHash"
        return f"{self._base_path}.schemaHash"
```
### 6.2. JSONata IR Helpers in Jinja
We expose an AST helper extension to Jinja (`jsonata`). It takes stringified paths from the proxies and securely formats them into valid JSONata logic.
```python
# Custom Jinja Extension loaded during sam build
class JsonataHelper:
    def getOrDefault(self, field_path: str, default_value: str) -> str:
        path = str(field_path)
        return f"$exists({path}) and {path} != null ? {path} : {default_value}"
    def hasValue(self, field_path: str) -> str:
        path = str(field_path)
        return f"$exists({path}) and {path} != null"
jinja_env.globals['jsonata'] = JsonataHelper()
jinja_env.globals['models'] = { "ComputeRequestPayload": ComputeRequestPayloadProxy() }
```
### 6.3. Jinja State Machine Definition (template.yaml)
Developers author the SFN YAML using these macros. If a property is typoed (`request.featureSettRef`), Pydantic throws an `AttributeError` and instantly fails the CI build.
```jinja
{% set request = models.ComputeRequestPayload %}
States:
  ValidatePayload:
    Type: Task
    Resource: !GetAtt ValidateLambda.Arn
    QueryLanguage: JSONata
    # 'hasValue' safely transpiles to "$exists(...) and ... != null"
    Condition: "{{ jsonata.hasValue(request.featureSetRef) }}"
    # 'getOrDefault' prevents runtime crashes on missing payload keys
    Output: "{ ...$states.input, 'schemaValidation': {{ jsonata.getOrDefault(request.featureSetRef.schemaHash, \"'default-hash'\") }} }"
    Next: RetrieveModelWeights
```

---

## 7. API Boundary: End-to-End Type Safety via OpenAPI
The boundary between Orchestrator (CDK) and Compute Engine (SAM) is API Gateway. 
### 7.1. Smithy API Definition
We define the HTTP interface natively in Smithy, generating a hardened OpenAPI 3.0 specification. To prevent malicious payload bloat bypassing the 256KB Step Function limit, we strictly enforce `@disableAdditionalProperties`.
```smithy
$version: "2.0"
namespace com.awstelemetry.api
use com.awstelemetry.models#ComputeRequestPayload
@aws.apigateway#requestValidator("full")
service ComputeService {
    version: "2026-03-07"
    operations: [InvokeCompute]
}
@http(method: "POST", uri: "/compute")
operation InvokeCompute {
    input: ComputeRequestPayload
}
```
### 7.2. OpenAPI Generation Config
The `smithy-build.json` automatically injects strict structural rules.
```json
{
    "version": "1.0",
    "plugins": {
        "openapi": {
            "service": "com.awstelemetry.api#ComputeService",
            "protocol": "aws.protocols#restJson1",
            "disableAdditionalProperties": true
        }
    }
}
```
During `sam build`, the OpenAPI exporter hardcodes `additionalProperties: false` onto every shape. API Gateway validates the request natively via the Request Validator. Any unmapped property injected into the payload is physically rejected with a **400 Bad Request** at the network edge before Lambda is invoked.

---

## 8. Payload Management: Cryptographic Schema Pinning & Claim-Check
AWS Step Functions enforce a strict **256KB** state limit. We leverage the **Claim-Check Pattern**: The Orchestrator offloads massive `FeatureSet` payloads to S3, and passes lightweight locators through the graph.
### 8.1. The Schema Drift Threat
If the Orchestrator SFN writes a version 1 `FeatureSet` to S3, but the Compute Engine reads it expecting version 2, an opaque `SerializationException` occurs at runtime deep within the pipeline.
### 8.2. Cryptographic Schema Pinning
Instead of resorting to third-party binary schemas like Protocol Buffers, we use the canonical Smithy AST.
1. **Build Time Code-Gen:** The Smithy plugin computes a SHA-256 hash of the full nested AST for any structure tagged `@claimCheckPayload`. This is embedded directly as a constant.
   ```kotlin
   // Auto-generated ClaimCheck constants
   object FeatureSetSchema {
       const val FINGERPRINT = "sha256:8f43a...c9d2"
   }
   ```
2. **Write Path (Orchestrator Lambda):** The writing logic hashes the payload and injects the AST fingerprint into S3 object metadata.
   ```kotlin
   val s3Key = "features/${input.sessionContext.correlationId}.json"
   s3Client.putObject(PutObjectRequest {
       bucket = featureBucket
       key = s3Key
       // Pin the schema AST hash
       metadata = mapOf("x-schema-hash" to FeatureSetSchema.FINGERPRINT)
       body = ByteStream.fromString(Json.encodeToString(featureSet))
   })
   return FeatureSetReference(s3Ref = S3Ref(bucket = featureBucket, key = s3Key), schemaHash = FeatureSetSchema.FINGERPRINT)
   ```
3. **Read Path (Compute Lambda):** The reading Lambda must assert the fingerprint match before attempting JSON deserialization.
   ```kotlin
   val response = s3Client.getObject(GetObjectRequest {
       bucket = input.featureSetRef.s3Ref.bucket
       key = input.featureSetRef.s3Ref.key
   })
   val storedHash = response.metadata["x-schema-hash"]
   // Deterministic verification prevents silent corruption
   require(storedHash == FeatureSetSchema.FINGERPRINT) {
       "Schema drift detected! Expected AST Hash ${FeatureSetSchema.FINGERPRINT}, got $storedHash. " +
       "The payload in S3 was written by an incompatible version of the Orchestrator."
   }
   val featureSet = Json.decodeFromString<FeatureSet>(response.body.decodeToString())
   ```

---

## 9. Observability: Coroutine-Safe Telemetry Engine
We explicitly reject generic AOP annotations (e.g., Lambda Powertools `@Metrics`, `@Tracing`). They tightly couple the application to Lambda infrastructure and natively break context propagation when Kotlin Coroutine dispatchers switch context (e.g., `withContext(Dispatchers.IO)`).
### 9.1. Dependency-Injected Telemetry Engine
We provide a `TelemetryEngine` contract powered by `aws.smithy.kotlin:telemetry-api`. It is compute-target agnostic (seamlessly runs on ECS), 100% unit-testable, and coroutine-safe via `MDCContext()`.
```kotlin
import aws.smithy.kotlin.runtime.telemetry.TelemetryProvider
import aws.smithy.kotlin.runtime.telemetry.trace.TraceSpan
import kotlinx.coroutines.withContext
import kotlinx.coroutines.slf4j.MDCContext
import org.slf4j.MDC
import kotlin.coroutines.coroutineContext
// Injectable interface 
interface TelemetryEngine {
    suspend fun <T> telemetryScope(crossinline block: suspend TelemetryContext.() -> T): T
}
class DefaultTelemetryEngine(private val provider: TelemetryProvider) : TelemetryEngine {
    override suspend inline fun <T> telemetryScope(crossinline block: suspend TelemetryContext.() -> T): T {
        // Extract the active trace span natively propagated by AWS SDK Kotlin from CoroutineContext
        val activeSpan = coroutineContext[TraceSpan] 
            ?: provider.tracerProvider.getOrCreateTracer("app").createSpan("HandlerSpan")
        val traceId = activeSpan.traceId ?: "unknown"
        // Inject Trace Context into SLF4J MDC for JSON structured logging natively
        MDC.put("trace_id", traceId)
        // COROUTINE SAFETY: MDC uses ThreadLocal by default. If the coroutine swaps dispatchers,
        // MDCContext() saves and restores the MDC state across thread boundaries automatically.
        // We inject the activeSpan to ensure nested AWS SDK calls automatically inherit it.
        val spanElement = activeSpan as? kotlin.coroutines.CoroutineContext.Element 
            ?: kotlin.coroutines.EmptyCoroutineContext
        val context = TelemetryContext(activeSpan, provider)
        return try {
            withContext(MDCContext() + spanElement) {
                context.block()
            }
        } finally {
            MDC.remove("trace_id")
        }
    }
}
```
### 9.2. Application Usage
Product engineers simply wrap logic in the DSL block. Standard SDK calls inherit tracing automatically. Metrics are accurately tied to distributed trace spans.
```kotlin
class AggregateFeaturesHandler(private val telemetry: TelemetryEngine) {
    suspend fun handle(input: MyCustomHandlerInput) = telemetry.telemetryScope {
        // Metric namespace and tracing span
        metric(namespace = "ComputeEngine", name = "AggregationStep") {
            // Log natively records JSON: { "message": "...", "trace_id": "...", "userId": "123" }
            log.info { "Performing aggregation for user ${input.userId}" }
            // Emits propagate simultaneously to: Span Attributes, CW Metrics, and MDC context
            emit(TelemetryKey.UserId, input.userId.id)
            // ... S3 client usage natively inherits active TraceSpan
        }
    }
}
```

---

## 10. Deployment: Immutable Versioning & Dynamic Pinning
Executions span hours (e.g. timeout of 3600s). Deploying Lambda updates over `$LATEST` guarantees a race condition where execution step 1 runs on Version N, and step 2 runs on Version N+1, corrupting state mid-flight.
### 10.1. Orchestrator (CDK) Dynamic Pinning
We extract `currentVersion` directly in the CDK. CDK computes a physical hash of the function's code and config. The SFN graph binds exclusively to this immutable Version ARN.
```typescript
const fetchMetadataFn = new lambda.Function(this, "FetchMetadataFn", {
    // ...
    currentVersionOptions: { removalPolicy: cdk.RemovalPolicy.RETAIN }
});
// Generates: arn:aws:lambda:...:FetchMetadataFn:42
const pinnedVersion = fetchMetadataFn.currentVersion; 
```
### 10.2. Compute Engine (SAM) Dynamic Pinning
AWS SAM natively manages version resources when `AutoPublishAlias` is defined. The `template.yaml` injects this version via CloudFormation intrinsic references.
### 10.3. Version Cleanup Garbage Collection
Retaining Lambda versions indefinitely scales endlessly. A scheduled Cron-based Lambda queries `ListExecutions` daily, identifying exactly which version ARNs are actively utilized by in-flight Step Functions, and safely garbage collects any unreferenced old versions.

---

## 11. Repository Structure & Build Pipeline
The mono-repo is orchestrated entirely by Gradle. Build phases physically prohibit infrastructure synth from executing if the Smithy schema validations fail.
```text
AWSTelemetry/
├── shared/                       # Canonical Smithy Source of Truth
│   ├── build.gradle.kts          # Drives Code-Gen Plugin execution
│   └── model/                    # .smithy definitions & traits
│
├── shared-types-kt/              # Auto-generated Kotlin Models & ClaimCheck Hashes
├── shared-types-ts/              # Auto-generated TS Interfaces & Phantom Contracts
├── openapi/                      # Auto-generated OpenAPI v3 (with additionalProperties: false)
│
├── orchestrator-cdk-ts/          # Orchestrator variant using TS CDK Wrapper (TypedLambdaInvoke)
├── orchestrator-cdk-kt/          # Orchestrator variant using Kotlin CDK Extension (.io)
│
└── compute-sam-kt/               # Compute Engine using SAM & Jinja
    ├── build.gradle.kts          # Business logic & Telemetry implementations
    └── template.yaml             # Jinja-templated SAM YAML using Pydantic Proxies
```
### 11.1. Pipeline Execution Order (Gradle Graph)
1. **`shared` Phase:** Executes `smithy-build`. Runs AST checks (Acyclic Mixin, ClaimCheck constraints). Generates TypeScript, Kotlin, OpenAPI specs, and Python Pydantic models.
2. **`shared-types` Phase:** Compiles generated models into static artifacts.
3. **Application Phase:** Compiles Lambda Handlers (`compute-sam-kt`, `orchestrator-lambdas`), asserting tests against business logic.
4. **Infrastructure Phase (CDK Synth & SAM Build):** Compiles the state machine DSL.
   * *Critical Guarantee:* If Step 1 (Smithy Validation) detects a missing null-check or an orphaned field, Step 4 physically cannot run.

---

## 12. Failure Modes & Rollback Strategy
| Failure Mode | Detection | Mitigation | Rollback / Resolution |
|-------------|-----------|------------|----------|
| **Schema Drift in S3 Claim-Check** | Read-path SHA-256 verification fails | `require()` throws deterministic error | Execution halts securely. No silent serialization corruption. Drain in-flight queues prior to major schema breaks. |
| **Compute Engine Timeout** | SFN throws `States.Timeout` | Caught natively by Smithy `@sfnCatch` | Transitions to a Dead-Letter Queue (DLQ) Fallback SFN State. |
| **API Payload Injection (Malicious)** | HTTP 400 Bad Request at API Gateway edge | Prevented by OpenAPI `additionalProperties: false` | No code change needed. API Gateway blocks the bloated payload automatically, protecting 256KB SFN sizes. |
| **MDC Thread Context Leakage** | Missing trace IDs in structured logs | Blocked by `MDCContext()` coroutine wrappers | No action needed. System is architecturally thread-safe. |
| **Deployment Race Conditions** | SFN executes old Lambda code mid-flight | Dynamically pinned Lambda versions via CDK `currentVersion` | New deployments spin up new immutable versions. Old versions gracefully retained via Garbage Collection. |

---

## Appendix A: Smithy Codegen Plugin Specification
The Code-Gen plugin acts as the enforcement engine. It implements the `SmithyBuildPlugin` SPI in Java.
* **TypeScriptContractGenerator:** Reads traits. Emits constants populated with strictly validated JSONata strings and `__phantomNext` typing.
* **KotlinDataClassGenerator:** Emits exact shape replicas with Kotlinx.Serialization annotations.
* **ClaimCheckHashGenerator:** Walks AST of structures tagged `@claimCheckPayload`, normalizes keys, generates SHA-256, and emits immutable constants (`FeatureSetSchema.FINGERPRINT`) in Kotlin artifacts.
* **PythonPydanticGenerator:** Generates Python AST proxies exposing nested attribute paths for Jinja context usage.

---

## Appendix B: Complete Dependency Matrix
| Scope | Dependency | Purpose |
|-------|------------|---------|
| **CDK Config** | `aws-cdk-lib: ^2.178.0` | Core CDK L2s with native JSONata support |
| **Kotlin App** | `org.jetbrains.kotlinx:kotlinx-coroutines-slf4j` | Core MDCContext wrapper |
| **Kotlin App** | `aws.smithy.kotlin:telemetry-api: 1.3.x` | Compute-agnostic tracing & spanning engine |
| **Kotlin App** | `org.slf4j:slf4j-api` | Standardized facade logging |
| **Smithy Core**| `software.amazon.smithy:smithy-openapi: 1.50.x` | API Gateway Swagger generator |
| **SAM Config** | `pydantic` (Python Build-Time) | Jinja context path validation engine |

---

## Appendix C: Full Implementation Code
For complete, production-ready templates including `template.yaml`, `OrchestratorStack.ts`, `OrchestratorStack.kt`, full Lambda Handlers, and the complete `TelemetryEngine.kt`, see the supplementary document: **[DESIGN-003-Code-Appendix.md](./DESIGN-003-Code-Appendix.md)**.
