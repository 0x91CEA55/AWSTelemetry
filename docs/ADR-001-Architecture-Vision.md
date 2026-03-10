# Architecture Decision Record 001: AWSTelemetry System Architecture & Tooling

## 1. Context and Problem Statement
We are building a multi-component recommendation system ("AWSTelemetry") akin to Spotify's engine, processing user metadata and computing recommendations. The system is split into two main components within the AWS ecosystem:
- **Component 1 (C1 - Orchestration Engine):** A Kotlin JVM component managed via AWS CDK (TypeScript), triggered by CloudWatch EventBridge, which orchestrates initial metadata aggregation.
- **Component 2 (C2 - Compute/Recommendation Engine):** A Kotlin JVM component managed via AWS SAM (YAML + Jinja), triggered via API Gateway, which performs heavy algorithmic computations.

Both components utilize AWS Step Functions (SFN) and AWS Lambda. We need a robust, type-safe, and highly reusable architecture that ensures consistency across deployments, especially given the potential for long-running state machine executions (spanning many hours) and the shared business domain between the components. The architecture must also be "cross-account ready," allowing C1 and C2 to reside in different AWS accounts if necessary.

## 2. Proposed Decisions & Vision

### 2.1. Unified Domain Modeling with Smithy & Compile-Time Safety
**Decision:** Utilize AWS Smithy as the single source of truth for domain modeling and enforce **absolute compile-time type safety** for state transitions.
**Details:**
- **Cross-Boundary Consistency:** Smithy defines the shared domain models, strictly governing the API Gateway network boundary via OpenAPI contract validation.
- **Type-Safe Infrastructure as Code (IaC):**
    - **For C1 (AWS CDK / TypeScript):** Smithy models are code-generated into TypeScript types alongside a bespoke codegen plugin that emits phantom types. This enables the CDK DSL to prove SFN inputs/outputs mathematically at compile time.
    - **For C2 (AWS SAM / YAML):** Smithy models are generated into Python models, which are parsed by a custom Jinja AST preprocessor to validate JSONata shapes before CFN synthesis.
- **Incremental State Modeling:** We discard loosely coupled mapping logic. SFN state accumulation is rigorously modeled using Smithy **mixins**. Step $N$ structurally inherits from Step $N-1$, ensuring the typescript DSL compiler strictly enforces the state machine DAG.

### 2.2. State Machine Dialect: JSONata
**Decision:** Adopt JSONata as the underlying data manipulation language for AWS Step Functions, replacing the traditional JSONPath.
**Details:**
- JSONata provides a more expressive and powerful query and transformation language.
- It integrates more cleanly with our strongly-typed Smithy-based schemas, allowing for sophisticated data shaping directly within the state machine definitions.

### 2.3. Deployment Safety via Dynamic Resource Pinning
**Decision:** Implement strict dynamic version pinning for all SFN and Lambda resources across both CDK and SAM.
**Details:**
- SFN executions span many hours. Relying on `$LATEST` or static aliases guarantees mid-flight breakages if contracts change during a deployment.
- We mandate the use of framework-native intrinsic resolution (e.g., `lambda.currentVersion` in CDK and `!Ref Function.Version` in SAM). This dynamically binds SFN steps to specific, immutable Lambda ARNs at synth-time, fully immunizing in-flight executions from subsequent deployment mutations.

### 2.4. Full-Spectrum Observability with OTel and X-Ray
**Decision:** Implement 100% End-to-End (E2E) tracing using AWS X-Ray with OpenTelemetry (OTel) instrumentation.
**Details:**
- **Unified Tracing:** Use `aws-sdk-kotlin` with the OTel instrumentation provider to ensure traces flow seamlessly from C1's EventBridge trigger through its SFN, across the API Gateway boundary to C2, and through C2's internal compute steps.
- **Context Propagation:** Ensure W3C Trace Context is propagated across all network and service boundaries, including nested SFN executions.

### 2.5. Build System & Project Structure
**Decision:** Utilize a Gradle-based mono-repo with submodules for C1 and C2, sharing a common Smithy model module.
**Details:**
- **Shared Schemas:** A dedicated Gradle project houses the Smithy models, serving as the sole source of truth for Kotlin code-gen (business logic) and IaC codegen.
- **Consistency:** Centralized build logic ensures consistent JVM runtimes and dependency management across both components.

### 2.6. The TypeScript/CDK Compilation Engine
**Decision:** We will develop a strict TypeScript compilation engine (DSL) over CDK constructs to enforce structural type safety for the SFN DAG.
**Details:**
- The engine relies entirely on phantom types emitted by Smithy codegen.
- It provides a compile-time proof that Step $N$'s input type perfectly matches Step $N-1$'s output type. If the data flow is broken, the CI build fails before synth.
- This eliminates the need for runtime schema validation within the SFN flow, shifting all contract validation to the compiler phase.

## 3. Consequences

**Positive:**
- **Absolute Type Safety:** A mathematically proven SFN flow at compile time, eliminating a massive class of runtime architectural drift.
- **Operational Excellence:** 100% trace visibility and an immutable deployment strategy that renders long-running workflows immune to subsequent deployments.
- **High Reusability:** Centralized Smithy models and reusable Jinja/JSONata layers drastically reduce boilerplate.

**Negative/Risks:**
- **Extreme Tooling Complexity:** Building the Smithy phantom-type codegen plugin and the Jinja AST processor is a significant engineering investment.
- **Build-Time Overhead:** Preprocessing steps and strict type-checking increase CI/CD execution times.
- **Steep Learning Curve:** Requires engineers to understand advanced TypeScript generics, Smithy mixin modeling, and custom AST compilation.