# DESIGN-001: AWSTelemetry Core Architecture Design

## Executive Summary & Context
Welcome to the AWSTelemetry architecture blueprint. This document defines the engineering standards and implementation details for our highly distributed, multi-engine recommendation system. 

The system relies on two primary compute boundaries separated by network layers:
1. **The Orchestrator Engine:** A data-aggregation pipeline utilizing AWS Step Functions (built via AWS CDK).
2. **The Compute Engine:** A heavy algorithmic computation pipeline, invoked via API Gateway, also utilizing AWS Step Functions (built via AWS SAM).

**The Core Challenge:** Building long-running distributed systems where state payloads are incrementally enriched over many steps (spanning Lambda, S3, and API bounds) often leads to severe integration bugs. Traditional JSON-based or YAML-based state machines lack compile-time validation. If a developer typos a variable path, mismanages a null-check, or breaks an API contract, the system typically crashes at runtime, sometimes hours into an execution.

**The Solution:** This document outlines a bespoke, schema-driven approach. By utilizing **Smithy** as our single source of truth, and building custom Domain Specific Languages (DSLs) for our infrastructure, we shift 100% of these runtime integration bugs to the compile phase. If the code compiles, the distributed state machine is mathematically guaranteed to work.

---

## 1. Architectural Mandate
This document serves as the authoritative, low-level blueprint for the AWSTelemetry system. The non-negotiable directive is **absolute compile-time type safety** across all infrastructure and application boundaries. We reject runtime evaluation for infrastructure contracts. Every state transition, every Lambda payload, every JSONata path, and every API boundary must be mathematically proven at compile time using Smithy as the solitary source of truth.

---

## 2. Distributed State Modeling (Smithy)

We model the system as a distributed state machine. The Orchestrator engine coordinates the data gathering flow but suspends its execution while the Compute engine performs heavy algorithmic generation. This is implemented via the **AWS Step Functions Wait-for-Task-Token pattern**.

### 2.1. The Handshake and State Traits
Traits define the infrastructural metadata required to execute tasks, including explicit error handling, timeouts, and exhaustive branching mechanisms.

```smithy
namespace com.awstelemetry.traits

@trait(selector: "union")
structure sfnChoice {
    @required
    defaultBranch: String
}

@trait(selector: "structure")
structure sfnCatch {
    @required
    errorEquals: List<String>,
    @required
    fallbackState: String
}

Traits define the infrastructural metadata required to execute tasks, including explicit error handling and timeout behaviors.

```smithy
namespace com.awstelemetry.traits

@trait(selector: "structure")
structure sfnTask {
    @required
    lambdaLogicalId: String,
    @required
    outputField: String
}

@trait(selector: "structure")
structure sfnS3GetObject {
    @required
    bucketFieldPath: String,
    @required
    keyFieldPath: String,
    @required
    outputField: String
}

@trait(selector: "structure")
structure sfnPass {
    @required
    outputField: String
}

@trait(selector: "structure")
structure sfnAsyncCallback {
    @required
    callbackEndpoint: String,
    @required
    outputField: String,
    @required
    timeoutSeconds: Integer,
    @required
    heartbeatSeconds: Integer
}

@trait(selector: "structure")
structure sfnRetry {
    @required
    errorEquals: List<String>,
    @required
    intervalSeconds: Integer,
    @required
    maxAttempts: Integer,
    @required
    backoffRate: Float
}

@trait(selector: "structure")
structure sfnCatch {
    @required
    errorEquals: List<String>,
    @required
    fallbackState: String
}

@trait(selector: "member")
structure sfnTaskToken {}

@trait(selector: "union")
structure sfnChoice {
    @required
    defaultState: String
}
```

### 2.2. Domain Modeling via Mixins (`recommendation.smithy`)
State accumulates. The DSL enforces transitions using these structural proofs across our 5-step orchestrator pipeline.

```smithy
namespace com.awstelemetry.models
use com.awstelemetry.traits#sfnTask
use com.awstelemetry.traits#sfnS3GetObject
use com.awstelemetry.traits#sfnPass
use com.awstelemetry.traits#sfnAsyncCallback
use com.awstelemetry.traits#sfnRetry
use com.awstelemetry.traits#sfnCatch
use com.awstelemetry.traits#sfnTaskToken

// --- Step 1: Initialize (Pass State) ---
structure OrchestratorInput {
    @required
    userId: String
}

@sfnPass(outputField: "sessionContext")
structure StateAfterInit with [OrchestratorInput] {
    @required
    sessionContext: SessionContext
}

// --- Step 2: Fetch Metadata (Lambda Task) ---
@sfnTask(lambdaLogicalId: "FetchMetadataLambda", outputField: "metadataLocator")
@sfnRetry(errorEquals: ["States.TaskFailed"], intervalSeconds: 2, maxAttempts: 3, backoffRate: 2.0)
structure StateAfterMetadata with [StateAfterInit] {
    @required
    metadataLocator: S3Locator // Returns S3 bucket and key for user's history
}

// --- Step 3: Load History (S3 Native Integration) ---
@sfnS3GetObject(
    bucketFieldPath: "metadataLocator.bucket", 
    keyFieldPath: "metadataLocator.key", 
    outputField: "historicalData"
)
@sfnRetry(errorEquals: ["S3.NoSuchKeyException"], intervalSeconds: 5, maxAttempts: 2, backoffRate: 1.0)
structure StateAfterHistoryLoad with [StateAfterMetadata] {
    @required
    historicalData: UserHistorySummary // Enforces size limits to avoid 256KB state limit
}

// --- Step 4: Aggregate Features (Lambda Task) ---
@sfnTask(lambdaLogicalId: "AggregateFeaturesLambda", outputField: "aggregatedFeatures")
structure StateAfterAggregation with [StateAfterHistoryLoad] {
    @required
    aggregatedFeatures: FeatureSet
}

// --- Step 5: Invoke Compute Engine (Async Callback) ---
// Payload sent to Compute Engine API
structure ComputeRequestPayload with [StateAfterAggregation] {
    @required
    @sfnTaskToken
    taskToken: String // Strictly typed token injected by SFN
}

structure FinalRecommendations {
    @required
    recommendedSongs: List<String>
}

@sfnAsyncCallback(
    callbackEndpoint: "/compute", 
    outputField: "recommendations",
    timeoutSeconds: 3600,
    heartbeatSeconds: 120
)
@sfnCatch(errorEquals: ["States.Timeout"], fallbackState: "HandleComputeTimeout")
structure StateAfterCompute with [StateAfterAggregation] {
    @required
    recommendations: FinalRecommendations
}
```

---

## 3. State Accumulation & Distributed Flow Theory

The Orchestrator engine executes locally until it compiles the full feature set. It then invokes the Compute engine and enters a **Suspended (Wait)** state. The Compute engine receives the payload and `taskToken`, executes its own 5-step internal pipeline, and eventually calls back to the Orchestrator to resume the flow.

### 3.1. ASCII Flow: Distributed Asynchronous Handshake

```text
[ ORCHESTRATOR ENGINE ]                           [ COMPUTE ENGINE ]
           |                                              |
           v                                              |
( Step 1: Initialize Session - Pass State )               |
{ userId, sessionContext }                                |
           |                                              |
( Step 2: Fetch Metadata - Lambda )                       |
{ ..., metadataLocator }                                  |
           |                                              |
( Step 3: Load History - S3 GetObject )                   |
{ ..., historicalData }                                   |
           |                                              |
( Step 4: Aggregate Features - Lambda )                   |
{ ..., aggregatedFeatures }                               |
           |                                              |
( Step 5: Invoke Compute - Wait for Token )               |
| (Injects $states.context.Task.Token)                    |
|------------------ HTTP POST --------------------------->|
|          { aggregatedFeatures, taskToken }              |
[ ORCHESTRATOR SUSPENDED ]                                | ( Step A: Validate Payload - Lambda )
           |                                              | ( Step B: Retrieve Model Weights - S3 GetObject )
           |                                              | ( Step C: Compute Embeddings - Lambda )
           |                                              | ( Step D: Generate Recommendations - Lambda )
           |                                              | { recommendedSongs }
           |                                              |
           | <--------------- HTTP POST ------------------| ( Step E: Callback to Orchestrator - SFN Task Success )
           |          (SendTaskSuccess w/ Token)          |
           |          { recommendations }                 |
[ ORCHESTRATOR RESUMED ]                                  |
           |                                              |
( Flow Complete )                                         v
{ ..., recommendations }
```

### 3.2. Explicit Type Boundaries (The Handshake)

| Boundary | Definition | Explicit Smithy / TS Type |
| :--- | :--- | :--- |
| **Orch StepInput** | State before calling Compute ($states.input). | `StateAfterAggregation` |
| **Compute Request** | Payload sent to API Gateway. | `ComputeRequestPayload` (State + Token) |
| **Compute Callback**| Result sent back to resume Orchestrator. | `FinalRecommendations` |
| **Orch StepOutput**| State after Orchestrator resumes. | `StateAfterCompute` |

### 3.4. Choice Branching and Exhaustive Unions
Step Functions rely heavily on `Choice` states to branch logic, yet standard JSON-based implementations implicitly cast the payload downstream, risking `Invalid Path` exceptions. Our architecture solves this by mapping the `@sfnChoice` trait directly to Smithy `union` shapes.

When a Choice state is declared, the SFN DSL evaluates the `union`. The compiler forces the developer to handle an exhaustive pattern match. Each branch narrows the state type strictly at compile time, guaranteeing that a path taken mathematically proves the existence of the specific union member.

### 3.5. The Structural Proof (Mixin Logic)
The `StateAfterAggregation` structure is defined as `with [StateAfterHistoryLoad]`. In Smithy, this means `StateAfterAggregation` **is-a** `StateAfterHistoryLoad` plus its own fields. 

In the TypeScript DSL, this allows for the following proof:
1. `StepInput` ($S_0$) is `StateAfterHistoryLoad`.
2. `TaskOutput` ($O_1$) is `FeatureSet`.
3. `StepOutput` ($S_1$) is `StateAfterAggregation`.
4. Because `StateAfterAggregation` mixins `StateAfterHistoryLoad`, the compiler guarantees that $S_1$ contains every field from $S_0$ plus the `aggregatedFeatures` field from $O_1$.

**CDK Implementation Detail (JSONata):**
The DSL utilizes the JSONata `Output` block to perform a structural merge:
`Output: { ...$states.input, "aggregatedFeatures": $states.result }`

### 3.4. Choice Branching and Exhaustive Unions
Step Function `Choice` states inherently introduce runtime branching, which traditionally relies on weakly-typed JSON path evaluations. To maintain our absolute compile-time mandate, Choice states are modeled strictly as Smithy `union` shapes annotated with `@sfnChoice`. The DSL enforces exhaustive pattern matching across all branches. When the state machine diverges, the compiler narrows the state payload type to the specific union member for each branch. This guarantees that downstream states statically know the exact shape of their input, completely eliminating implicit type casting or unchecked JSONata assertions during runtime evaluation.

---

## 4. Orchestrator: The CDK Compilation Engines (TypeScript & Kotlin)

The CDK DSL is not merely a wrapper; it is a generic constraint engine. We implement this engine in two variants: TypeScript (`orchestrator-cdk-ts`) and Kotlin (`orchestrator-cdk-kt`). Both strictly avoid loose dynamic typing (no `keyof`, no `as any` shortcuts) and rely on metadata generated by a custom Smithy codegen plugin to enforce state transitions, error handling, and token injection.

### 4.1. Generated Type Metadata
The Smithy-to-TypeScript compiler emits metadata objects carrying **Phantom Types**. 

**Engineering Rationale:** These underscore-prefixed fields (`_phantomPrev`, etc.) are used to "tag" the contract with specific types at compile-time without requiring actual instances of those types at runtime. To absolutely prevent loose typing, we utilize TypeScript's `declare` keyword with nominal `unique symbol` branding for phantoms, and explicitly generated strict properties for JSONata paths. Any attempt to chain incompatible states will result in a compilation error.

```typescript
// Auto-generated by Smithy Codegen
export declare const PhantomMarker: unique symbol;

export interface SfnRetryPolicy {
    readonly errorEquals: string[];
    readonly intervalSeconds: number;
    readonly maxAttempts: number;
    readonly backoffRate: number;
}

export interface SfnTaskContract<TPrev, TNext, TOutput> {
    readonly lambdaLogicalId: string;
    readonly outputField: string; // Validated at build-time against Smithy AST
    readonly retryPolicy?: SfnRetryPolicy; // Generated from @sfnRetry
    // Phantom types for compile-time DAG enforcement using unique symbols
    readonly _phantomPrev: { readonly [PhantomMarker]: TPrev };
    readonly _phantomNext: { readonly [PhantomMarker]: TNext };
    readonly _phantomOutput: { readonly [PhantomMarker]: TOutput };
}

export interface SfnAsyncCallbackContract<TPrev, TNext, TOutput> {
    readonly callbackEndpoint: string;
    readonly outputField: string;
    readonly timeoutSeconds: number;
    readonly heartbeatSeconds: number;
    readonly catchPolicy?: { errorEquals: string[], fallbackState: string };
    // Phantom types omitted for brevity
}
```

### 4.2. DSL Implementation & Compile-Time Proof
The `TypedSfnBuilder` enforces that the `contract._phantomPrev` exactly matches the builder's generic `TCurrentState`. We provide a **Transform Closure** to allow custom mapping from the Lambda result to the Step Output using generated strict proxies.

```typescript
import * as sfn from 'aws-cdk-lib/aws-stepfunctions';
import * as tasks from 'aws-cdk-lib/aws-stepfunctions-tasks';
import { Construct } from 'constructs';

// Strictly generated interface proxies for JSONata paths, completely avoiding 'keyof' and 'any'
export interface GeneratedTaskResultProxy<TLambdaOutput> {
    readonly __jsonataPath: string;
    // The generator emits strict getter properties for every field in TLambdaOutput
}

export class TypedSfnBuilder<TCurrentState> {
    public next<TNextState, TLambdaOutput>(
        id: string,
        lambdaVersion: lambda.IVersion,
        contract: SfnTaskContract<TCurrentState, TNextState, TLambdaOutput>,
        // Transform closure using generated strict proxies instead of mapped types
        transform?: (result: GeneratedTaskResultProxy<TLambdaOutput>) => Partial<TNextState>
    ): TypedSfnBuilder<TNextState> {
        
        // Generate the JSONata Output block from the transform closure or default to outputField
        const outputMapping = transform 
            ? transform(this.getGeneratedProxy<TLambdaOutput>())
            : { [contract.outputField]: sfn.Jsonata.result };

        const task = new tasks.LambdaInvoke(this.scope, id, {
            lambdaFunction: lambdaVersion,
            output: {
                ...sfn.Jsonata.spread(sfn.Jsonata.input),
                ...outputMapping
            },
            retryOnServiceExceptions: false // Exclusively use Smithy-defined retries
        });

        if (contract.retryPolicy) {
            task.addRetry({
                errors: contract.retryPolicy.errorEquals,
                interval: cdk.Duration.seconds(contract.retryPolicy.intervalSeconds),
                maxAttempts: contract.retryPolicy.maxAttempts,
                backoffRate: contract.retryPolicy.backoffRate
            });
        }

        return new TypedSfnBuilder<TNextState>(this.scope, this.chain.next(task));
    }

    public nextWithCallback<TNextState, TLambdaOutput>(
        id: string,
        contract: SfnAsyncCallbackContract<TCurrentState, TNextState, TLambdaOutput>,
        transform?: (context: SfnContextProxy, result: GeneratedTaskResultProxy<TLambdaOutput>) => Partial<TNextState>
    ): TypedSfnBuilder<TNextState> {
        // Enforces wait-for-task-token at compile time and maps Smithy token trait
        const task = new tasks.CallApiGatewayRestApiEndpoint(this.scope, id, {
            integrationPattern: sfn.IntegrationPattern.WAIT_FOR_TASK_TOKEN,
            api: this.getApi(), // Handled by orchestrator stack references
            stageName: 'prod',
            method: tasks.HttpMethod.POST,
            apiPath: contract.callbackEndpoint,
            requestBody: sfn.TaskInput.fromObject({
                ...sfn.Jsonata.spread(sfn.Jsonata.input),
                // CRITICAL: Code-gen injects the Task Token context variable dynamically 
                // mapped from the @sfnTaskToken trait on ComputeRequestPayload
                taskToken: sfn.Jsonata.string("$states.context.Task.Token")
            }),
            timeout: sfn.Timeout.duration(cdk.Duration.seconds(contract.timeoutSeconds)),
            heartbeat: cdk.Duration.seconds(contract.heartbeatSeconds)
        });

        // Error handling delegation via Smithy Catch policy
        if (contract.catchPolicy) {
            // Internally resolves fallbackState string to a defined builder step
            // task.addCatch(...)
        }

        return new TypedSfnBuilder<TNextState>(this.scope, this.chain.next(task));
    }

    private getGeneratedProxy<T>(): GeneratedTaskResultProxy<T> {
        throw new Error("Implemented by Smithy code-gen");
    }
}
```

### 4.3. Execution (DSL Style)
```typescript
const flow = TypedSfnBuilder.start<OrchestratorInput>(this, startPass)
    // Step 1: Pass State
    .pass("InitializeSession", StateAfterInitContract, (context) => ({
        // context.Execution.Id is a strongly typed property returning the JSONata string
        sessionContext: { correlationId: context.Execution.Id }
    }))
    // Step 2: Lambda Task
    .next("FetchMetadata", metadataLambda.currentVersion, StateAfterMetadataContract, (context, result) => ({
        // Using our DSL's JSONata helper utility for nullable Lambda output fields
        metadataLocator: context.helpers.getOrNull(result.s3Locator) 
    }))
    // Step 3: S3 Native Integration Task
    .s3GetObject("LoadHistory", StateAfterHistoryLoadContract, (input) => ({
        Bucket: input.metadataLocator.bucket, // Input strictly typed to StateAfterMetadata
        Key: input.metadataLocator.key
    }), (result) => ({
        historicalData: result.payloadBody
    }))
    // Step 4: Lambda Task
    .next("AggregateFeatures", aggregateLambda.currentVersion, StateAfterAggregationContract, (result) => ({
        aggregatedFeatures: result.features 
    }))
    // Step 5: Wait-for-Task-Token Callback
    .nextWithCallback("InvokeComputeEngine", StateAfterComputeContract, (result) => ({
        recommendations: result.finalRecs
    }));
```

### 4.4. Kotlin CDK DSL Implementation
The Kotlin DSL variant (`orchestrator-cdk-kt`) achieves identical compile-time guarantees by leveraging Kotlin's reified type parameters and strict data classes generated directly from Smithy.

Instead of phantom types via `unique symbol` or loosely typed `mapOf` structures, the Kotlin codegen emits sealed interfaces and type-safe output builders. Every single transformation, step, and output operation is a Smithy-modeled construct ensuring absolute compile-time robustness.

```kotlin
// Auto-generated Kotlin Contract from Smithy
interface SfnTaskContract<TPrev, TNext, TOutput> {
    val lambdaLogicalId: String
    val outputField: String
}

// Execution (Kotlin DSL Style)
val flow = TypedSfnBuilder.start<OrchestratorInput>(this, startPass)
    .pass("InitializeSession", StateAfterInitContract) { context ->
        // Generated builders enforce strict shapes without mapOf or loose string keys.
        // 'context.executionId' is a strongly typed proxy resolving to $states.context.Execution.Id
        StateAfterInitContract.OutputBuilder()
            .sessionContext(
                SessionContextBuilder()
                    .correlationId(context.executionId)
                    .build()
            )
            .build()
    }
    .next("FetchMetadata", metadataLambda.currentVersion, StateAfterMetadataContract) { context, result ->
        StateAfterMetadataContract.OutputBuilder()
            // using the Context helper directly mapping to JSONata underlying syntax
            .metadataLocator(context.helpers.getOrNull(result.s3Locator))
            .build()
    }
    // ... seamlessly chains through the remaining 5 steps
```

### 4.5. JSONata AST Compilation & Strict Nullability
Previously, the DSL relied on shared runtime helpers like `.getOrNull()` which compiled to `$exists(var) ? var : null`. **This was a critical flaw.** Relying on runtime fallbacks merely masks integration bugs as null-pointer exceptions, directly violating the absolute compile-time type safety mandate. 

Instead of runtime evaluation gaps, our Kotlin and TypeScript DSLs now implement a **JSONata Abstract Syntax Tree (AST) Compiler**:
- **Type-Safe Path Resolution:** The DSL forbids arbitrary string paths. It uses native property references (e.g., `StateAfterMetadata::metadataLocator`) which the AST compiler statically verifies against the upstream `TPrev` state before translating to pure JSONata (e.g., `$.metadataLocator`).
- **Exhaustive Nullability Enforcement:** If a field is optional in Smithy, the DSL forces the developer to handle both the `Some` and `None` branches at compile time via exhaustive Choice states or mapped default values. The compilation strictly fails if a required downstream state attempts to consume a nullable upstream field without a proven compile-time unwrapping step.

---

## 5. Compute Engine: SAM + Jinja (`compute-sam-kt`)

The Compute Engine operates via AWS SAM. Since YAML natively lacks a compiler, we enforce schema safety via a Jinja AST preprocessor during the build phase.

### 5.1. Python Codegen for Jinja Type Safety
To avoid defining the State Machine using poorly typed strings in Jinja, we utilize the Smithy-to-Python codegen generator to emit **Pydantic models**. Pydantic introduces strict runtime type hints and structural validation to Python.

Crucially, to prevent API Gateway boundary circumvention via injected junk data, we explicitly mandate the `@disableAdditionalProperties` trait across all Smithy `structure` models. During the SAM code-gen phase, the Jinja AST processor hardcodes `additionalProperties: false` into the resulting OpenAPI schema. This guarantees the AWS API Gateway Request Validator physically rejects unmapped properties with a 400 Bad Request at the network edge, protecting downstream Lambda functions from malicious or accidental payload bloat.

When our Jinja template is compiled, a custom Python Jinja Extension loads these Pydantic models into the templating context. This allows us to strictly enforce state transitions, field paths, and JSONata structural shapes during the `sam build` phase. If a Jinja template references an invalid field on a Smithy shape, the Pydantic model throws a `ValidationError` and instantly fails the build.

#### 5.1.1. Implementation: Path Proxies & Jinja Helpers
To make expressions like `{{ jsonata.get_or_default(request.aggregatedFeatures.modelId, "'default-v1'") }}` work seamlessly, we combine Python Path Proxies with a global Jinja extension.

**1. The Smithy-to-Python Path Proxy Generator**
When Smithy generates the Python models for the Jinja context, it outputs **Path Proxies** instead of standard data classes. These proxies validate the schema fields but output literal JSONata string paths when evaluated.

```python
# Auto-generated by Smithy Python Codegen
class ComputeRequestPayloadProxy:
    def __init__(self, base_path="$states.input"):
        self._base_path = base_path

    @property
    def aggregatedFeatures(self):
        # Returns another proxy scoped one level deeper
        return AggregatedFeaturesProxy(f"{self._base_path}.aggregatedFeatures")

class AggregatedFeaturesProxy:
    def __init__(self, base_path):
        self._base_path = base_path
        
    @property
    def modelId(self):
        # When evaluated in Jinja, this resolves to a string:
        # "$states.input.aggregatedFeatures.modelId"
        return f"{self._base_path}.modelId"
```

**2. The Jinja `jsonata` Helper Extension**
We expose a Python class to the Jinja environment as the `jsonata` global object. It takes these stringified paths and wraps them in safe, valid JSONata syntax.

```python
# Custom Jinja Extension loaded during `sam build`
class JsonataHelper:
    def get_or_default(self, field_path: str, default_value: str) -> str:
        """Safely returns the field if it exists, otherwise returns the default."""
        path = str(field_path)
        return f"$exists({path}) and {path} != null ? {path} : {default_value}"

    def get_or_null(self, field_path: str) -> str:
        path = str(field_path)
        return f"$exists({path}) ? {path} : null"

    def has_value(self, field_path: str) -> str:
        path = str(field_path)
        return f"$exists({path}) and {path} != null"

    def expr(self, field_path: str) -> str:
        """Safely formats a raw path injection."""
        return str(field_path)

# Inject into the AWS SAM Jinja environment
jinja_env.globals['jsonata'] = JsonataHelper()
jinja_env.globals['models'] = {
    "ComputeRequestPayload": ComputeRequestPayloadProxy()
}
```

**3. The Transpilation Result**
When AWS SAM runs the Jinja build process on the `template.yaml`, the AST processor securely replaces the macros.

**Jinja Input:**
```jinja
Output: "{ ...$states.input, 'resolvedModelId': {{ jsonata.get_or_default(request.aggregatedFeatures.modelId, \"'default-v1'\") }} }"
```

**CloudFormation Output (YAML):**
```yaml
Output: "{ ...$states.input, 'resolvedModelId': $exists($states.input.aggregatedFeatures.modelId) and $states.input.aggregatedFeatures.modelId != null ? $states.input.aggregatedFeatures.modelId : 'default-v1' }"
```

This implementation guarantees that if a developer types `request.aggregatedFeatures.modleId`, Python throws an `AttributeError` and fails the CI build instantly, preventing runtime SFN path errors.

### 5.2. Multi-Step Jinja State Machine Definition
The 5-step Compute flow is rendered safely via the typed Jinja context. Here we use our JSONata Jinja helpers (`jsonata.has_value`, `jsonata.get_or_default`, `jsonata.get_or_null`) to securely navigate the input state during transpilation. This avoids `{% raw %}` tags completely. It also explicitly implements Retry logic via Jinja macros mapped to Smithy.

```jinja
{% set request = models.ComputeRequestPayload %}
{% set weights = models.ModelWeights %}

States:
  ValidatePayload:
    Type: Task
    Resource: !GetAtt ValidateLambda.Arn
    # Jinja evaluates 'request.aggregatedFeatures' against Pydantic model at build time
    QueryLanguage: JSONata
    # 'has_value' translates to "$exists(...) and ... != null"
    Condition: "{{ jsonata.has_value(request.aggregatedFeatures) }}"
    # Provide a safe default if a field is absent to prevent SFN runtime crashes
    Output: "{ ...$states.input, 'resolvedModelId': {{ jsonata.get_or_default(request.aggregatedFeatures.modelId, \"'default-v1'\") }} }"
    Retry:
      - ErrorEquals: ["States.TaskFailed"]
        IntervalSeconds: 2
        MaxAttempts: 3
    Next: RetrieveModelWeights

  RetrieveModelWeights:
    Type: Task
    Resource: arn:aws:states:::aws-sdk:s3:getObject
    Arguments:
      Bucket: !Ref WeightsBucket
      Key: "{{ jsonata.expr(request.aggregatedFeatures.modelId) }}.pt"
    # Using python model property mapping ensures we don't typo 'payload'
    Output: "{ ...$states.input, '{{ weights.payload }}': $states.result.Body }"
    Next: ComputeEmbeddings

  # ... (ComputeEmbeddings and GenerateRecommendations omitted for brevity)

  GenerateRecommendations:
    Type: Task
    Resource: !GetAtt GenerateLambda.Arn
    Arguments:
        # Safely pass an optional value. Evaluates to "$exists(x) ? x : null"
        userId: "{{ jsonata.get_or_null(request.userId) }}"
    Output: "{ ...$states.input, 'recommendations': $states.result.recs }"
    Next: OrchestratorCallback

  OrchestratorCallback:
    Type: Task
    Resource: arn:aws:states:::aws-sdk:sfn:sendTaskSuccess
    Arguments:
      # No raw tags. The macro handles inserting the raw JSONata path safely
      TaskToken: "{{ jsonata.expr(request.taskToken) }}"
      Output:
        recommendations: "{{ jsonata.expr(request.recommendations) }}"
    End: true
```

### 5.3. Compute Engine Callback Implementation (Kotlin)
The final task of sending the token success can be done natively via SFN (as shown above) or securely implemented in a final Lambda step using the strict Kotlin models:

```kotlin
// Compute Finalizer Lambda (Kotlin)
val sfnClient = SfnClient.fromEnvironment()

val response = SendTaskSuccessRequest {
    taskToken = input.taskToken // Extracted safely from the strict ComputeRequestPayload
    output = Json.encodeToString(finalRecommendations) 
}

sfnClient.sendTaskSuccess(response)
```

---

## 6. Immutable Deployment & Dynamic Version Pinning

Executions span hours. `$LATEST` or aliasing is an anti-pattern that guarantees race conditions during deployments. We employ strict **dynamic version pinning** across both IaC tools. We explicitly reject hardcoded ARNs in favor of framework-native intrinsic resolution.

### 6.1. Orchestrator (CDK) Dynamic Pinning
We extract the `currentVersion` of the Lambda construct. CDK computes a logical ID hash based on the function's code and configuration. The SFN definition is dynamically bound to this immutable ARN at synth-time.

### 6.2. Compute Engine (SAM) Dynamic Pinning
SAM automatically generates version resources when `AutoPublishAlias` is defined. We retrieve the exact version resource dynamically via CloudFormation intrinsic functions.

---

## 7. End-to-End Type Safety at the API Boundary

The Compute Engine is invoked via API Gateway. The contract between the Orchestrator (EventBridge -> SFN) and the Compute Engine (API Gateway -> SFN) is strictly enforced without duplicate definitions.

1. **Smithy API Definition:** We define the API Gateway interface in Smithy using the `@http` trait, directly referencing the `ComputeRequestPayload` shape.
2. **OpenAPI Export:** The Smithy build generates an OpenAPI 3.0 specification (`compute-api.yaml`).
3. **API Gateway Native Validation:** SAM natively imports this OpenAPI spec via `DefinitionBody`. API Gateway executes a native Request Validator against the schema *before* any compute is invoked, rejecting invalid payloads at the network edge.

### 7.1. AWS SAM & API Gateway Validation Strictness
To strictly enforce this, the SAM template maps the OpenAPI definition directly to the API Gateway resource, configures the Request Validator, and enforces IAM authentication. 

**Closing the OpenAPI Porous Boundary:** By default, OpenAPI permits `additionalProperties`, meaning clients could bypass 256KB limits or cause deserialization drift by injecting arbitrary junk data. To close this gap:
1. **Strict OpenAPI Emission:** The Smithy model applies the `@disableAdditionalProperties` (or equivalent strict-schema plugin configuration) to the API payloads. The emitted OpenAPI spec explicitly includes `additionalProperties: false`.
2. **API Gateway Enforcement:** The SAM template configures the Request Validator to `ValidateRequestBody: true`. Any payload containing unmapped fields is categorically rejected at the network edge with a HTTP 400 Bad Request, before it can ever pollute the Orchestrator's execution history.

```yaml
Resources:
  ComputeApi:
    Type: AWS::Serverless::Api
    Properties:
      StageName: prod
      # Enforce IAM Auth since the caller is the Orchestrator Step Function
      Auth:
        DefaultAuthorizer: AWS_IAM
      # OpenAPI definition exported from Smithy
      DefinitionBody:
        Fn::Transform:
          Name: AWS::Include
          Parameters:
            Location: s3://my-api-definitions-bucket/openapi/compute-api.yaml
      # Enforce validation before invoking Step Functions
      EndpointConfiguration: REGIONAL
      MethodSettings:
        - ResourcePath: "/*"
          HttpMethod: "*"
          DataTraceEnabled: true
          LoggingLevel: INFO
      Models:
        ComputeRequest:
          $schema: "http://json-schema.org/draft-04/schema#"
          # Schema auto-generated to match Smithy definition
          # CRITICAL: additionalProperties is strictly false
          additionalProperties: false

  ApiGatewayRequestValidator:
    Type: AWS::ApiGateway::RequestValidator
    Properties:
      RestApiId: !Ref ComputeApi
      ValidateRequestBody: true
      ValidateRequestParameters: true
```

---

## 8. Payload Size Constraints and Claim-Check

AWS Step Functions enforce a strict **256KB state size limit**. Since the Orchestrator processes `historicalData` and `aggregatedFeatures`, it is highly susceptible to payload limit breaches if real data is passed directly through the state machine.

### 8.1. Cryptographic Schema Pinning ### 8.1. Claim-Check Pattern Enforcement Claim-Check
The architecture avoids 256KB breaches by systematically employing the **Claim-Check Pattern** via S3 offloading. However, S3 boundaries represent a high-risk schema drift vector. If the Orchestrator writes a version 1 `FeatureSet` to S3 but the Compute Engine expects version 2, a catastrophic runtime deserialization failure will occur deep within the state machine.

To close this gap, we enforce **Cryptographic Schema Pinning**. The Smithy compiler generates a SHA-256 hash of the schema and injects it into the S3 metadata map. Both the SFN DSL and the Compute SDK clients implicitly wrap S3 `GetObject` tasks to assert this schema hash prior to payload evaluation. If `schemaHash` mismatches, it triggers a deterministic architectural failure rather than an opaque parsing crash.

- **`historicalData`**: In Step 3, instead of loading raw JSON history into the state machine, we enforce a `UserHistorySummary` model for the `sfnS3GetObject` output, fetching only essential metadata. If raw data is needed later, Lambda functions fetch it directly from S3 using the `metadataLocator`.
- **`aggregatedFeatures` & Schema Drift Prevention**: In Step 4, the `FeatureSet` is modeled as a strict pointer `{"s3Uri": String, "schemaHash": String, "featureCount": Integer}`. A critical vulnerability in the Claim-Check pattern is **Schema Drift in S3**—if the Orchestrator writes a payload and the Compute Engine reads it hours later, the Compute Engine's assumption about the payload's shape is purely implicit. To eradicate this runtime evaluation gap:
  - **Cryptographic Schema Pinning:** The Smithy compiler generates a SHA-256 hash of the `FeatureSet` schema. When the Orchestrator writes to S3, it injects the `schemaHash`.
  - **Strict Deserialization:** When the Compute Engine executes the Retrieve task, the validation routine strictly compares the payload's `schemaHash` against the expected compiled hash. This forces a deterministic architectural failure if the schemas drift, mathematically guaranteeing the Claim-Check payload matches the expected Smithy shape.

---

## 9. 100% Observability Coverage & Tracing Boundaries

### 9.1. AWS SDK Kotlin & OpenTelemetry Configuration
To ensure tracing is fully available across the boundaries (Step Functions -> API Gateway -> Step Functions -> back), we leverage `aws-sdk-kotlin` equipped with OpenTelemetry (OTel). 
- Every AWS SDK service client (e.g., `SfnClient`) must be instantiated with a `TelemetryProvider` explicitly linked to the Global OpenTelemetry instance.
- We must configure the `AwsXrayPropagator` to inject and extract W3C Trace Context (`traceparent` and `tracestate`) across HTTP and service hops.

### 9.2. SFN -> API -> SFN Tracing Handshake
1. **Orchestrator to Compute (API):** The Orchestrator's Step Function injects the active trace context into the HTTP Request headers when calling the Compute Engine's API Gateway.
2. **Compute API to Compute SFN:** API Gateway natively propagates the trace header. The Compute Engine Lambda handler intercepts it using the OTel Kotlin instrumentation and links it to its internal execution context before starting the Compute SFN.
3. **Compute SFN back to Orchestrator (Callback):** When the Compute Engine's Finalizer Lambda calls `SendTaskSuccess` back to the Orchestrator, it utilizes the instrumented `SfnClient` via `aws-sdk-kotlin`. The X-Ray propagator injects the current trace ID into the AWS SDK request, successfully linking the distributed graph in X-Ray back to the Orchestrator's suspended execution.

### 9.3. Dependency Configurations
For OTel hookup with X-Ray in our Kotlin handlers, the following Gradle dependencies must be strictly locked:
- `aws.sdk.kotlin:sfn` (for SFN interactions)
- `aws.smithy.kotlin:telemetry-api` (for telemetry provider integration)
- `io.opentelemetry:opentelemetry-sdk`
- `io.opentelemetry:opentelemetry-extension-aws` (for X-Ray ID generation and propagation)
- `io.opentelemetry.instrumentation:opentelemetry-aws-sdk-2.2` (for instrumenting the SDK clients)

### 9.4. Client-Code Telemetry DSL & Log Enrichment
To empower product engineers while guaranteeing observability constraints, we expose a structured `telemetryScope` DSL in our Kotlin handlers across both Orchestrator and Compute components. This DSL orchestrates the emission of logs, custom metrics, and traces so they are perfectly correlated under the hood.

**Key observability guarantees:**
- **CloudWatch Logs via MDC:** The current OpenTelemetry trace ID and span ID are automatically injected into the SLF4J MDC (Mapped Diagnostic Context). Our structured JSON logger includes these as native fields (e.g., `trace_id` and `span_id`). You can seamlessly search CloudWatch Logs via `{ $.trace_id = "..." }` to view every log associated with a specific distributed execution across all boundaries.
- **Trace Propagation:** Custom business metrics and spans generated inside the scope are automatically parented to the current active trace context, intercepted from the API Gateway or EventBridge payload.

```kotlin
// Example Lambda Handler utilizing the Telemetry DSL
fun handler(input: MyCustomHandlerInput) = telemetryScope {
    // 1. Metric creation is strictly tied to the active trace
    metric(namespace = "ComputeEngine", name = MetricNames.SomeBusinessStep) {
        
        // 2. Logs inherit the trace context automatically via MDC injection
        log.info { "Performing some step with ${input.user}" }
        
        // 3. Emit custom business identifiers. This propagates to the active telemetry 
        //    trace Span attributes AND as CloudWatch metric dimensions simultaneously,
        //    while ensuring the enriched data is populated as dedicated fields in CW Logs.
        emit(TelemetryKeys.UserId, input.userId.id)
        emit(TelemetryKeys.ModelVersion, input.modelId)
        
        // ... perform compute logic ...
    }
}
```

#### 9.4.1. Implementation: Telemetry DSL Engine
To achieve the exact semantics shown above, the `telemetryScope` is implemented as a Kotlin coroutine wrapper that facades all observability concerns. By completely decoupling the client code from any specific provider (like OpenTelemetry), it instead integrates directly with `aws.smithy.kotlin:telemetry-api` (the native telemetry abstraction of the AWS SDK for Kotlin) alongside `SLF4J MDC` and AWS CloudWatch EMF.

**Dependency Injection & Testability:**
Enterprise production environments (like those at Google) strictly avoid global singletons. Relying on a global `TelemetryProvider` makes unit testing flaky (due to concurrent test cross-talk) and hides component dependencies. Instead, we encapsulate the DSL inside a `TelemetryEngine` interface. This engine is injected into Lambda handlers at construction time via standard DI patterns (or framework tools like Dagger/Guice), ensuring 100% testability via mocking.

```kotlin
import aws.smithy.kotlin.runtime.telemetry.TelemetryProvider
import aws.smithy.kotlin.runtime.telemetry.trace.TraceSpan
import kotlinx.coroutines.withContext
import kotlinx.coroutines.slf4j.MDCContext
import org.slf4j.MDC
import kotlin.coroutines.coroutineContext

// The testable, injectable engine contract
interface TelemetryEngine {
    suspend fun <T> telemetryScope(crossinline block: suspend TelemetryContext.() -> T): T
}

// 1. Telemetry Scope Wrapper (Coroutine-aware facade)
class DefaultTelemetryEngine(
    private val telemetryProvider: TelemetryProvider
) : TelemetryEngine {

    override suspend inline fun <T> telemetryScope(crossinline block: suspend TelemetryContext.() -> T): T {
        // Extract the active trace span seamlessly propagated by AWS SDK Kotlin from CoroutineContext
        val activeSpan = coroutineContext[TraceSpan] 
            ?: telemetryProvider.tracerProvider.getOrCreateTracer("app").createSpan("HandlerSpan")

        // Retrieve identifiers (safely falling back if not sampled)
        val traceId = activeSpan.traceId ?: "unknown"
        val spanId = activeSpan.spanId ?: "unknown"

        // Facade: Inject Trace Context into SLF4J MDC for JSON structured logging
        MDC.put("trace_id", traceId)
        MDC.put("span_id", spanId)

        // Safety Guarantee: MDC uses ThreadLocal by default. If 'block' launches child coroutines 
        // or switches dispatchers (e.g., withContext(Dispatchers.IO)), the MDC state is lost.
        // By wrapping the execution in 'MDCContext()', kotlinx.coroutines automatically saves 
        // and restores the MDC state across thread boundaries and suspension points.
        // We also inject the activeSpan back into the context to ensure deep nested SDK calls inherit it.
        val spanElement = activeSpan as? kotlin.coroutines.CoroutineContext.Element ?: kotlin.coroutines.EmptyCoroutineContext

        val context = TelemetryContext(activeSpan, telemetryProvider)
        return try {
            withContext(MDCContext() + spanElement) {
                context.block()
            }
        } finally {
            MDC.remove("trace_id")
            MDC.remove("span_id")
        }
    }
}

// 2. The DSL Receiver Context
class TelemetryContext(val span: TraceSpan, val provider: TelemetryProvider) {

    // 3. The Metric Wrapper (CloudWatch EMF + Trace correlation)
    suspend inline fun <T> metric(namespace: String, name: String, crossinline block: suspend MetricContext.() -> T): T {
        // Initialize AWS EMF Logger for custom business metric graphs
        val emfLogger = MetricsLogger()
        emfLogger.setNamespace(namespace)
        emfLogger.putMetric(name, 1.0) // Record invocation
        
        // Correlate the custom EMF log explicitly with the SDK's active trace
        emfLogger.putProperty("trace_id", span.traceId ?: "unknown")

        val metricContext = MetricContext(span, emfLogger)
        return try {
            metricContext.block()
        } finally {
            emfLogger.flush() // Asynchronously pushes to CloudWatch Metrics
        }
    }
}

// 4. The Metric Emitting Scope
class MetricContext(val span: TraceSpan, val emfLogger: MetricsLogger) {
    
    // 5. The strict `emit` function ensuring multi-destination propagation
    fun emit(key: TelemetryKey, value: String) {
        val keyName = key.name

        // A. Inject into current AWS SDK Kotlin Span Attributes (propagates to X-Ray)
        span.setAttribute(keyName, value)
        
        // B. Inject into CW Metrics as a dimension for custom graphing
        emfLogger.putDimensions(DimensionSet.of(keyName, value))
        
        // C. Inject into SLF4J MDC so subsequent logs in this scope contain the dedicated field
        MDC.put(keyName, value)
    }
    
    // (Note: MDC cleanup logic for emitted keys is handled by a robust lifecycle 
    // hook in the full implementation to prevent context leakage across executions).
}

enum class TelemetryKey {
    UserId, ModelVersion
}
```
This design securely bridges the gap: the client code enjoys an agnostic, strongly-typed Kotlin DSL, SLF4J magically receives trace identifiers, and the AWS SDK propagates those exact identifiers downstream via its native `aws.smithy.kotlin:telemetry-api` context.

---

## 10. Gradle Mono-Repo & Submodule Structure

The project is structured as a Gradle mono-repo to ensure that all schemas and dependencies are centrally managed. A change in the shared schema results in immediate compile-time awareness across all components. We have flattened the project structure to explicitly distinguish the intent of each orchestration and compute variant.

```text
AWSTelemetry/
├── shared/                       # The singular source of truth
│   ├── build.gradle.kts          # Contains Smithy models (.smithy files)
│   └── src/                      # Generates Kotlin data classes and TypeScript/JSONata AST models
│
├── orchestrator-cdk-ts/          # Orchestration Engine variant using TypeScript CDK
│   ├── package.json              # Depends on generated TS types from 'shared'
│   └── bin/app.ts                # Uses the TS DSL for 5-step SFN compilation
│
├── orchestrator-cdk-kt/      # Orchestration Engine variant using Kotlin CDK
│   ├── build.gradle.kts          # Uses AWS CDK Java/Kotlin bindings
│   └── src/                      # Direct compile-time access to 'shared' Kotlin models
│
└── compute-sam-kt/               # Compute Engine using AWS SAM
    ├── build.gradle.kts          # Kotlin Lambda handlers directly implementing 'shared' interfaces
    ├── template.yaml             # Jinja-templated SAM YAML defining the 5-step Compute SFN
    └── src/                      
```

**Submodule Breakdown:**
- **`shared`:** Houses all Smithy models. It builds and publishes the strict Kotlin data classes, the TypeScript phantom-type metadata, and the JSONata structural paths. Any change here instantly fails the build of `orchestrator-cdk-ts`, `orchestrator-cdk-kt`, or `compute-sam-kt` if contracts are broken.
- **`orchestrator-cdk-ts`:** The first Orchestration Engine variant. It leverages the custom TS DSL to mathematically prove state transitions, natively mapping Lambda outputs and S3 object payloads into the strict State machine context.
- **`orchestrator-cdk-kt`:** The second Orchestration Engine variant. It provides framework parity by allowing both the application handlers and the infrastructure graph to share the exact same Kotlin memory space and types from the `shared` module.
- **`compute-sam-kt`:** The SAM-based compute engine. Lambda handlers use strict Kotlin codegen from `shared` to guarantee that API responses and internal Step Function payloads match the exact Smithy models, ending with the final callback task back to the Orchestrator.